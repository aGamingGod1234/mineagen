package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.server.WorldMemory;
import dev.agaminggod.mineagen.server.perception.ObservationVisibility;
import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import dev.agaminggod.mineagen.server.perception.ThreatPerception;
import dev.agaminggod.mineagen.server.runtime.DesiredBlockState;
import dev.agaminggod.mineagen.server.runtime.TargetSightline;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

/**
 * build structure:"plan": builds a whole {@link BuildPlan} from the bag. It looks round, picks level ground when no place
 * is given, checks the material before it touches anything, opens what is to be open, then places what it can from where it
 * stands, walks to the reachable spot that reaches most of the rest, and where none does steps up on a pillar it digs away
 * again. What it has built it remembers, so the same order goes on where it was stopped. Switch build.plan.
 */
public final class ServerPlanController implements ServerController {
	private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(ServerPlanController.class);
	/** How far from the body the plan's nearest side may lie; farther, the order says to walk there first. */
	static final int MAX_START_DISTANCE = 24;
	private static final int SITE_RADIUS = 10;
	/** Without a place in sight it walks to look from others: so many, no nearer to each other, no farther from the first. */
	private static final int MAX_SCOUTS = 6, MAX_SITE_LOOKS = 12, SCOUT_APART = 7, SCOUT_RADIUS = 28;
	/** Ground this uneven under the plan, on average in blocks a column, is no site to choose unasked. */
	private static final double MAX_SITE_COST = 1.5D;
	private static final int WALKABLE_NODES = 2_500, NODES_A_TICK = 80, SIGHT_CHECKS_A_TICK = 24, COLUMNS_A_TICK = 120;
	/** Layers above the lowest one unfinished that are built along with it. */
	private static final int LAYERS_AT_ONCE = 2;
	/** A line for every cell and phase, to read where the time goes: -Dmineagen.build.plan.trace=true. */
	private static final boolean TRACE = Boolean.getBoolean("mineagen.build.plan.trace");
	private static final int MAX_PILLAR = 12, ROOF_NODES = 80;
	private static final int CELL_TRIES = 3, SCORE_CHECKS = 8;
	private static final int CELLS_A_LOOK_TICK = 1_200, CELLS_A_WORK_TICK = 80;
	private static final int MAX_BARREN_WALKS = 8, MAX_RIMS = 6;
	private static final long DIG_TIMEOUT_MS = 12_000L;
	private static final int SURVEY_AGAIN_TICKS = 600;
	private static final long SEARCH_NANOS_A_TICK = 4_000_000L;
	private static final float[][] LOOKS = looks();

	/** Off unless -Dmineagen.build.plan=true. */
	public static boolean enabled() {
		return dev.agaminggod.mineagen.server.Switches.get("build.plan");
	}

	/** The face to click and the point to look at for it; refusals are thrown as {@link AgentDomainException}. */
	public record Click(Direction face, Vec3 look) { }

	public interface Hands {
		Click aim(ServerPlayer body, BlockPos at, String item, DesiredBlockState desired);
		/** One placement along the current look; null when the block stands, else why not. */
		String place(ServerPlayer body, BlockPos at, Direction face, String item, DesiredBlockState desired);
		ServerController clear(ServerPlayer body, BlockPos at, long timeoutMs);
		ServerBuildController.Environment building();
	}

	private enum Phase { SURVEY, SITE, SCOUT, CHECK, WORK, SEARCH, DESCEND }

	/** A plan cell in the world. */
	private static final class Work {
		final BlockPos at;
		final BuildPlan.Kind kind;
		/** Leaves beside the plan: cut for room to walk and see, no harm done when they stay. */
		boolean trim;
		/** A block of the body's own pillar, left standing when it walked off onto a roof. */
		boolean own;
		/** A plant or thin snow that hides the ground to work on: done only when the cell is empty. */
		boolean cover;
		/** A block of its own set beside a drawn one that has nothing to be clicked on, and taken away after. */
		boolean prop;
		/** Walled in on the side it must be laid from: goes in with the walls, before that side is closed. */
		boolean early;
		/** The trunk of a tree in the way. */
		boolean tree;
		/** The turn of the furniture right under it, which it would bury: a pot on a barrel goes in with the barrel, after it. */
		int after;
		int tries, waited;
		String why = "";
		Work(BlockPos at, BuildPlan.Kind kind) { this.at = at; this.kind = kind; }
	}

	/** What a body has built of its last plan: the place, and the cells that stood as drawn. */
	private static final class Note {
		final ResourceKey<Level> dimension;
		final int hash;
		final BlockPos at;
		final Set<BlockPos> done = ConcurrentHashMap.newKeySet();
		volatile boolean finished;
		/** What it laid where the eye could not follow, until that cell is seen again. */
		final Map<Long, BlockState> laidUnseen = new ConcurrentHashMap<>();
		/** Pillars it was stopped on or walked off, still to be taken away. */
		final List<Tower> towers = new java.util.concurrent.CopyOnWriteArrayList<>();
		/** The place as the last order saw it, for the one that goes on. */
		final Map<Long, BlockState> saw = new ConcurrentHashMap<>();
		Note(ResourceKey<Level> dimension, int hash, BlockPos at) { this.dimension = dimension; this.hash = hash; this.at = at; }
	}
	/** The last plans of each body, newest first. */
	private static final Map<UUID, List<Note>> NOTES = WorldMemory.perWorld(new ConcurrentHashMap<>());
	private static final int MAX_NOTES = 8;

	private List<Note> notes(ServerPlayer player) { return NOTES.computeIfAbsent(player.getUUID(), key -> new java.util.concurrent.CopyOnWriteArrayList<>()); }

	private final BuildPlan plan;
	private final boolean partial;
	private final long deadline;
	private final Hands hands;
	private BlockPos origin;
	private Phase phase = Phase.SURVEY;
	private ResourceKey<Level> dimension;
	private float lastHealth;
	private Note note;
	private int rims;

	private List<Work> left = new ArrayList<>();
	private final List<Work> failed = new ArrayList<>();
	private final Set<BlockPos> solidPlan = new HashSet<>(), drawn = new HashSet<>();
	/** Cells of a footing two or more deep: what lies over them has to come out before they can be laid. */
	private final Set<BlockPos> buried = new HashSet<>();
	private int total, standing, placed, opened, retriedAt = -1, activeStage;
	private int proppedAt = -1;
	private final Map<BlockPos, Integer> coverTries = new HashMap<>(), wentToLook = new HashMap<>();
	private final Set<BlockPos> lookedFrom = new HashSet<>();

	private ServerController child;
	private Work childFor;
	private ServerNavigationController walk;
	private BlockPos walkTo;
	/** Where a way that bends round a wall is walked through, spot by spot: a walk of its own only heads for its end. */
	private final ArrayDeque<BlockPos> legs = new ArrayDeque<>();
	private BlockPos lastLeg;
	/** The way it walks as it last saw it: a walk by itself forgets in seconds the ground behind a door or under a floor. */
	private Map<BlockPos, BlockState> trail = Map.of();
	private final List<BlockPos> doorsOnTrail = new ArrayList<>();
	private int pause;

	private final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<BlockState> lastSeen = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
	/** The block laid last: looked at once more at once, or the next order still remembers its cell empty. */
	private BlockPos laid;
	private BlockState laidAs;
	private long laidAt;
	private static final int LOOK_AFTER_TICKS = 4;
	private int glanced;
	private int look, surveys, siteLooks, jumps, freedAt = -1, cameDownAt = -1, lookedAgainAt = -1;
	private long surveyedAt = Long.MIN_VALUE / 2, tick;
	private boolean lookOnly, rechecked;

	private Work current;
	private Click click;
	private int currentTicks, sameLuck;
	/** Cells that did not work from this spot, and cells already looked at from it. */
	private final Set<BlockPos> stuckHere = new HashSet<>(), lookedHere = new HashSet<>();
	private BlockPos lookAt;
	private int lookTicks;
	/** Spots that gave nothing since the last block done. */
	private final Set<BlockPos> triedSpots = new HashSet<>(), unreachable = new HashSet<>(), blocked = new HashSet<>();
	/** Walks since the last block done; past {@link #MAX_BARREN_WALKS} the nearest cell is given up. */
	private int barren;

	private Search search;
	private Site site;
	private String noSite = "";
	private static final int CUT_RINGS = 3;
	private final Set<BlockPos> cutLeaves = new HashSet<>();
	private int cutRing;
	/** The way down or out from the spot it stands on, and a cell thought closed while it looks for another. */
	private List<BlockPos> wayOut = List.of();
	private BlockPos wayFrom, shut;
	private static final int WAY_NODES = 800;
	private boolean cutAny;
	/** Where it stood to look for a place, the first one first. */
	private final List<BlockPos> scouted = new ArrayList<>();
	/** The pillar the body stands on: its foot, or null. */
	private BlockPos pillarFoot;
	private int pillarTop;
	/** Pillars it walked off, onto a wall or a roof: the way down again, and to be taken away. */
	private record Tower(BlockPos foot, BlockPos top) { }
	private final List<Tower> towers = new ArrayList<>();
	private Tower goingDown;
	/** Blocks of its own pillars it did not get away. */
	private final Set<BlockPos> stillThere = new HashSet<>();
	private int falls;
	private int descendTries, middled = Integer.MIN_VALUE;
	/** Cells leaned out for in vain, or being leaned out for. */
	private final Set<BlockPos> leaned = new HashSet<>();
	private boolean leaning;
	private final Set<BlockPos> clearedPlants = new HashSet<>();
	/** Cells whose plant or snow was looked at once. */
	private final Set<BlockPos> uncovered = new HashSet<>();
	/** Its own props, each with the cell it was set for, and the cells a prop was tried for. */
	private final Map<BlockPos, Work> props = new HashMap<>();
	private final Set<BlockPos> propped = new HashSet<>();
	/** Cells left open until the block that is laid from there stands. */
	private final Map<BlockPos, Work> held = new HashMap<>();
	/** Blocks laid by an earlier order and not seen again since. */
	private final Set<BlockPos> fromMemory = new HashSet<>(), reopened = new HashSet<>();
	/** So many blocks of somebody's in the drawing's place are a stray torch or fence; more are a building. */
	private static final int MAX_FOREIGN = 3;
	/** Leaves cut for a cell they hide, with the count of blocks laid then: from a wall or roof laid since, they are tried again. */
	private final Map<BlockPos, Integer> cutRound = new HashMap<>(), cutBare = new HashMap<>();
	/** Holes under doors and carpets, filled so that they stand. */
	private final Set<BlockPos> footed = new HashSet<>();

	ServerPlanController(BuildPlan plan, BlockPos at, boolean partial, long timeoutMs, long now, Hands hands) {
		this.plan = plan;
		this.origin = at == null ? null : at.immutable();
		this.partial = partial;
		this.deadline = now + timeoutMs;
		this.hands = hands;
	}

	/** The order as the protocol checked it; what its block names mean is read here. */
	public static ServerPlanController of(com.google.gson.JsonObject arguments, BlockPos at, long timeoutMs, long now, Hands hands) {
		return new ServerPlanController(BuildPlan.parse(arguments), at, arguments.has("partial") && arguments.get("partial").getAsBoolean(), timeoutMs, now, hands);
	}

	private void trace(ServerPlayer player, String what) {
		if (TRACE) LOGGER.info("[plan-trace] t{} {} at {} {}", tick, phase, xyz(player.blockPosition()), what);
	}

	@Override
	public TickResult tick(ServerPlayer player, long now) {
		tick++;
		if (now >= deadline) return end(player, TickResult.timedOut("BUILD_TIMEOUT", facts() + "; the time limit ran out" + again(), progress()));
		if (!player.isAlive()) return fail(player, "AGENT_DEAD", "The body died while building");
		if (dimension == null) { dimension = player.level().dimension(); lastHealth = player.getHealth(); }
		if (!player.level().dimension().equals(dimension)) return fail(player, "ACTION_DIMENSION_CHANGED", "The body changed dimension");
		TickResult danger = danger(player);
		if (danger != null) return danger;
		if (phase != Phase.SURVEY) glance(player, CELLS_A_WORK_TICK);
		if (laid != null) {
			BlockState seen = known(player, laid);
			if (tick - laidAt > LOOK_AFTER_TICKS) {
				if (seen == null || seen.canBeReplaced()) note.laidUnseen.put(laid.asLong(), laidAs);
				laid = null;
			}
		}
		if (child != null) return childTick(player, now);
		if (walk != null) {
			if (!doorsOnTrail.isEmpty()) seeDoors(player);
			TickResult moved = walk.tick(player, now);
			if (moved.state() == State.RUNNING) return running();
			walk.cancel(player);
			walk = null;
			if (moved.state() == State.SUCCEEDED && lastLeg != walkTo) { nextLeg(now); return running(); }
			newSpot();
			trace(player, "walk ended " + moved.reasonCode());
			if (goingDown != null) {
				Tower tower = goingDown;
				goingDown = null;
				towers.remove(tower);
				if (player.blockPosition().equals(tower.top())) { pillarFoot = tower.foot(); pillarTop = tower.top().getY(); phase = Phase.DESCEND; return running(); }
				takeAway(tower);
			}
			// On the top of a ladder its rim holds the feet up: the walk down it never starts.
			BlockState under = moved.state() == State.SUCCEEDED || !player.onGround() ? null : known(player, player.blockPosition().below());
			if (under != null && under.getBlock() instanceof net.minecraft.world.level.block.LadderBlock && rims++ < MAX_RIMS) {
				trace(player, "steps off the top of the ladder");
				childFor = null;
				child = EdgeLean.offRim(player.blockPosition().immutable(), under.getValue(net.minecraft.world.level.block.LadderBlock.FACING));
				return running();
			}
			if (moved.state() != State.SUCCEEDED) {
				triedSpots.add(walkTo);
				unreachable.add(walkTo);
				// Where the way up got stuck, the next spot over is no better to go by.
				if (lastLeg != walkTo && lastLeg.getY() > player.blockPosition().getY()) for (BlockPos at : BlockPos.betweenClosed(lastLeg.offset(-1, 0, -1), lastLeg.offset(1, 0, 1))) blocked.add(at.immutable());
				LOGGER.info("[plan] {} walk to {} failed: {} {}", name(player), xyz(walkTo), moved.reasonCode(), moved.message());
			}
			return running();
		}
		if (pause > 0) { pause--; return running(); }
		return switch (phase) {
			case SURVEY -> survey(player);
			case SITE -> siteTick(player);
			case SCOUT -> scoutTick(player, now);
			case CHECK -> check(player);
			case WORK -> work(player, now);
			case SEARCH -> searchTick(player, now);
			case DESCEND -> descend(player, now);
		};
	}

	@Override
	public void cancel(ServerPlayer player) {
		if (child != null) child.cancel(player);
		child = null;
		if (walk != null) walk.cancel(player);
		walk = null;
		if (note == null) return;
		note.saw.putAll(lastSeen);
		for (Tower tower : towers) if (!note.towers.contains(tower)) note.towers.add(tower);
		towers.clear();
		if (pillarFoot != null && pillarTop > pillarFoot.getY()) note.towers.add(new Tower(pillarFoot, pillarFoot.atY(pillarTop)));
		pillarFoot = null;
		// What it had begun to take down is still its own, block on block a pillar again.
		Set<BlockPos> own = new HashSet<>(stillThere);
		for (Work work : left) if (work.own) own.add(work.at);
		for (BlockPos at : own) {
			if (own.contains(at.below())) continue;
			BlockPos top = at.above();
			while (own.contains(top)) top = top.above();
			if (!note.towers.contains(new Tower(at, top))) note.towers.add(new Tower(at, top));
		}
		for (BlockPos at : props.keySet()) if (left.stream().noneMatch(work -> work.prop && work.at.equals(at))) note.towers.add(new Tower(at, at.above()));
		props.clear();
	}

	// Looking round and the site

	private static float[][] looks() {
		List<float[]> out = new ArrayList<>();
		for (int yaw = 0; yaw < 360; yaw += 45) out.add(new float[] { yaw, yaw % 90 == 0 ? 25.0F : 50.0F });
		for (int yaw = 315; yaw >= 0; yaw -= 45) out.add(new float[] { yaw, yaw % 90 == 0 ? 55.0F : 15.0F });
		return out.toArray(new float[0][]);
	}
	/** Looked round once more, it looks up too: a step up on a roof needs the sky over it known. */
	private static final float[][] LOOKS_AGAIN = java.util.stream.Stream.concat(Arrays.stream(LOOKS), java.util.stream.IntStream.range(0, 8).mapToObj(i -> new float[] { i * 45, -30.0F })).toArray(float[][]::new);

	private TickResult survey(ServerPlayer player) {
		if (look == 0 && surveys == 0 && origin == null) {
			// An unfinished plan of this shape goes on where it stands.
			Note last = notes(player).stream().filter(old -> !old.finished && old.hash == plan.hash && old.dimension.equals(dimension) && distanceTo(player, old.at) <= MAX_START_DISTANCE).findFirst().orElse(null);
			if (last != null) origin = last.at;
			else {
				TickResult missing = missing(player, plan.materials(), Math.min(MAX_PILLAR, plan.high.getY() - 3));
				if (missing != null) return missing;
			}
		}
		if (origin != null && distanceTo(player, origin) > MAX_START_DISTANCE) return fail(player, "BUILD_NO_SITE", String.format(Locale.ROOT,
				"The place for the plan, %s to %s, is %.0f blocks away; travel_to within %d blocks of it first. Nothing was touched",
				xyz(origin.offset(plan.low)), xyz(origin.offset(plan.high)), distanceTo(player, origin), MAX_START_DISTANCE));
		float[][] looks = lookOnly ? LOOKS_AGAIN : LOOKS;
		if (look < looks.length) {
			float[] angles = looks[look];
			double yaw = Math.toRadians(angles[0]), pitch = Math.toRadians(angles[1]);
			Vec3 point = player.getEyePosition().add(-Math.sin(yaw) * Math.cos(pitch) * 8.0D, -Math.sin(pitch) * 8.0D, Math.cos(yaw) * Math.cos(pitch) * 8.0D);
			if (lookTicks < 16) {
				if (!ServerLookController.turnToward(player, point) && ++lookTicks < 16) return running();
				lookTicks = 16;
				glanced = 0;
			}
			if (glance(player, CELLS_A_LOOK_TICK)) { look++; lookTicks = 0; }
			return running();
		}
		surveys++;
		surveyedAt = tick;
		look = 0;
		if (lookOnly) { lookOnly = false; phase = Phase.WORK; return running(); }
		phase = origin == null ? Phase.SITE : Phase.CHECK;
		return running();
	}

	/** Heights of the seen ground round the body, read a few columns a tick, then the place where the plan costs least. */
	private static final class Site {
		final Map<Long, Integer> height = new HashMap<>();
		final Map<Long, Double> extra = new HashMap<>();
		final List<long[]> columns = new ArrayList<>();
		/** Columns with leaves and with trunks: a trunk without leaves near is somebody's wall. */
		final Set<Long> leaves = new HashSet<>();
		final List<int[]> logs = new ArrayList<>();
		int next;
	}
	private static final int NO_GROUND = Integer.MIN_VALUE, FORBIDDEN = Integer.MIN_VALUE + 1;

	private TickResult siteTick(ServerPlayer player) {
		BlockPos feet = player.blockPosition();
		int sizeX = plan.high.getX() - plan.low.getX() + 1, sizeZ = plan.high.getZ() - plan.low.getZ() + 1;
		int reachX = SITE_RADIUS + (sizeX + 1) / 2, reachZ = SITE_RADIUS + (sizeZ + 1) / 2;
		if (site == null) {
			site = new Site();
			for (int x = -reachX; x <= reachX; x++) for (int z = -reachZ; z <= reachZ; z++) site.columns.add(new long[] { feet.getX() + x, feet.getZ() + z });
		}
		for (int i = 0; i < COLUMNS_A_TICK && site.next < site.columns.size(); i++) {
			long[] column = site.columns.get(site.next++);
			column(player, feet.getY(), (int) column[0], (int) column[1]);
		}
		if (site.next < site.columns.size()) return running();
		for (int[] log : site.logs) {
			boolean tree = false;
			for (int x = -2; x <= 2 && !tree; x++) for (int z = -2; z <= 2; z++) if (site.leaves.contains(key(log[0] + x, log[1] + z))) { tree = true; break; }
			if (!tree) site.height.put(key(log[0], log[1]), FORBIDDEN);
		}
		BlockPos best = null;
		double bestCost = Double.MAX_VALUE;
		int unseen = 0, uneven = 0, taken = 0;
		int[] heights = new int[sizeX * sizeZ];
		int stride = sizeX * sizeZ > 1_000 ? 4 : sizeX * sizeZ > 250 ? 2 : 1;
		for (int dx = -SITE_RADIUS; dx <= SITE_RADIUS; dx += stride) for (int dz = -SITE_RADIUS; dz <= SITE_RADIUS; dz += stride) {
			int westX = feet.getX() + dx - sizeX / 2, northZ = feet.getZ() + dz - sizeZ / 2;
			int known = 0, blank = 0;
			double extra = 0.0D;
			boolean forbidden = false;
			for (int x = 0; x < sizeX && !forbidden; x++) for (int z = 0; z < sizeZ; z++) {
				long key = key(westX + x, northZ + z);
				int height = site.height.getOrDefault(key, NO_GROUND);
				if (height == FORBIDDEN) { forbidden = true; break; }
				if (height == NO_GROUND) blank++;
				else { heights[known++] = height; extra += site.extra.getOrDefault(key, 0.0D); }
			}
			if (forbidden) { taken++; continue; }
			if (blank * 4 > sizeX * sizeZ) { unseen++; continue; }
			Arrays.sort(heights, 0, known);
			int ground = heights[known / 2];
			double cost = extra + blank;
			for (int i = 0; i < known; i++) cost += Math.abs(heights[i] - ground);
			cost /= sizeX * sizeZ;
			if (cost > MAX_SITE_COST) { uneven++; continue; }
			cost += 0.03D * Math.hypot(dx, dz);
			if (cost < bestCost) { bestCost = cost; best = new BlockPos(westX - plan.low.getX(), ground, northZ - plan.low.getZ()); }
		}
		site = null;
		if (best == null) {
			// Looking again from the same spot, with the leaves round it cut, is not another spot.
			if (!scouted.contains(feet)) scouted.add(feet.immutable());
			noSite = String.format(Locale.ROOT, "No level open ground of %d by %d blocks within %d blocks, looked at from %d spots: from the last, of the places tried %d stood on water, lava or something built, %d were too uneven, %d were not in sight."
					+ " Travel to open ground, or give at to build here anyway. Nothing was touched", sizeX, sizeZ, SITE_RADIUS, scouted.size(), taken, uneven, unseen);
			LOGGER.info("[plan] {} finds no place from {}: {} taken, {} uneven, {} unseen", name(player), xyz(feet), taken, uneven, unseen);
			// A walk to another spot that never left this one ends too.
			if (scouted.size() > MAX_SCOUTS || ++siteLooks >= MAX_SITE_LOOKS) return fail(player, "BUILD_NO_SITE", noSite);
			search = null;
			phase = Phase.SCOUT;
			return running();
		}
		origin = best;
		phase = Phase.CHECK;
		return running();
	}

	/** Walks to a spot away from those it has looked from, under open sky rather than leaves, and looks round there. */
	private TickResult scoutTick(ServerPlayer player, long now) {
		if (search == null) {
			search = new Search();
			search.active = List.of();
			search.open.add(new Node(player.blockPosition().immutable(), 0.0D, null));
			search.seen.add(player.blockPosition().immutable());
		}
		if (!spread(player, search, System.nanoTime() + SEARCH_NANOS_A_TICK)) return running();
		BlockPos best = null;
		double bestWorth = Double.NEGATIVE_INFINITY;
		for (Node node : search.spots) {
			if (unreachable.contains(node.at()) || hangs(player, node.at()) || Math.sqrt(node.at().distSqr(scouted.getFirst())) > SCOUT_RADIUS) continue;
			double apart = Double.MAX_VALUE;
			for (BlockPos at : scouted) apart = Math.min(apart, Math.sqrt(node.at().distSqr(at)));
			if (apart < SCOUT_APART) continue;
			double worth = Math.min(apart, 2.0D * SCOUT_APART) - 0.25D * node.walked();
			for (int up = 2; up <= 6; up++) { BlockState over = known(player, node.at().above(up)); if (over != null && over.is(BlockTags.LEAVES)) { worth -= 4.0D; break; } }
			if (worth > bestWorth) { bestWorth = worth; best = node.at(); }
		}
		if (TRACE) {
			BlockPos feet = player.blockPosition();
			StringBuilder round = new StringBuilder();
			for (int y = -1; y <= 2; y++) for (Direction way : Direction.Plane.HORIZONTAL) for (int far = 0; far <= 2; far++) { BlockState there = known(player, feet.relative(way, far).above(y)); round.append(way.getName().charAt(0)).append(far).append('y').append(y).append('=').append(there == null ? "?" : describe(there)).append(' '); }
			trace(player, "scouts " + search.spots.size() + " spots, " + lastSeen.size() + " cells seen; " + round);
		}
		if (best == null) return cutOut(player, now) ? running() : fail(player, "BUILD_NO_SITE", noSite);
		LOGGER.info("[plan] {} walks from {} to {} to look for a place", name(player), xyz(player.blockPosition()), xyz(best));
		walkTo(player, best, now);
		phase = Phase.SURVEY;
		return running();
	}

	/** Stuck in leaves, blind or shut in: cuts those it stands in, then those round it, ring by ring, and looks round after each ring. */
	private boolean cutOut(ServerPlayer player, long now) {
		BlockPos feet = player.blockPosition();
		while (cutRing <= CUT_RINGS) {
			for (int y : new int[] { 1, 0 }) for (int x = -cutRing; x <= cutRing; x++) for (int z = -cutRing; z <= cutRing; z++) {
				if (Math.abs(x) + Math.abs(z) != cutRing) continue;
				BlockPos at = feet.offset(x, y, z);
				BlockState state = known(player, at);
				if (state == null || !state.is(BlockTags.LEAVES) || !cutLeaves.add(at)) continue;
				try {
					child = hands.clear(player, at, DIG_TIMEOUT_MS);
					childFor = null;
					cutAny = true;
					trace(player, "cuts itself out, leaves at " + xyz(at));
					return true;
				} catch (AgentDomainException refused) {
					trace(player, "leaves at " + xyz(at) + " stay: " + refused.code());
				}
			}
			cutRing++;
			if (!cutAny) continue;
			cutAny = false;
			search = null;
			phase = Phase.SURVEY;
			return true;
		}
		return false;
	}

	/** The seen ground in this column near the body's height; trees count as work, water, lava and built blocks rule it out. */
	private void column(ServerPlayer player, int feetY, int x, int z) {
		double extra = 0.0D;
		int height = NO_GROUND;
		for (int y = feetY + 6; y >= feetY - 6; y--) {
			BlockState state = known(player, new BlockPos(x, y, z));
			if (state == null || state.isAir()) continue;
			if (!state.getFluidState().isEmpty()) { height = FORBIDDEN; break; }
			// Torches, signs, plates, buttons and rails are somebody's.
			if (state.is(BlockTags.WALL_POST_OVERRIDE) || state.is(BlockTags.RAILS) || state.is(BlockTags.BUTTONS) || state.is(BlockTags.CROPS)) { height = FORBIDDEN; break; }
			if (state.canBeReplaced() || state.getCollisionShape(player.level(), new BlockPos(x, y, z)).isEmpty()) continue;
			if (state.is(BlockTags.LEAVES)) { extra += 0.3D; site.leaves.add(key(x, z)); continue; }
			if (state.is(BlockTags.LOGS)) { extra += 1.0D; site.logs.add(new int[] { x, z }); continue; }
			height = natural(state) ? y : FORBIDDEN;
			break;
		}
		if (height == NO_GROUND) return;
		site.height.put(key(x, z), height);
		if (extra > 0.0D) site.extra.put(key(x, z), extra);
	}

	private static boolean natural(BlockState state) {
		return state.is(BlockTags.DIRT) || state.is(BlockTags.SAND) || state.is(BlockTags.TERRACOTTA) || state.is(BlockTags.BASE_STONE_OVERWORLD) || state.is(BlockTags.BASE_STONE_NETHER)
				|| state.is(Blocks.GRASS_BLOCK) || state.is(Blocks.PODZOL) || state.is(Blocks.MYCELIUM) || state.is(Blocks.GRAVEL) || state.is(Blocks.SANDSTONE) || state.is(Blocks.RED_SANDSTONE)
				|| state.is(Blocks.SNOW_BLOCK) || state.is(Blocks.SNOW) || state.is(Blocks.CLAY) || state.is(Blocks.MOSS_BLOCK) || state.is(Blocks.CALCITE) || state.is(Blocks.END_STONE);
	}

	/** What only a hand makes or lays: a wall, a window, furniture, a field. */
	private static boolean made(BlockState state) {
		net.minecraft.world.level.block.Block block = state.getBlock();
		if (natural(state) || state.is(BlockTags.LOGS) || state.is(BlockTags.LEAVES)) return false;
		if (state.hasBlockEntity() || block instanceof net.minecraft.world.level.block.StairBlock || block instanceof net.minecraft.world.level.block.SlabBlock || block instanceof net.minecraft.world.level.block.DoorBlock
				|| block instanceof net.minecraft.world.level.block.FenceBlock || block instanceof net.minecraft.world.level.block.FenceGateBlock || block instanceof net.minecraft.world.level.block.WallBlock
				|| block instanceof net.minecraft.world.level.block.BedBlock || block instanceof net.minecraft.world.level.block.CarpetBlock || block instanceof net.minecraft.world.level.block.LadderBlock
				|| block instanceof net.minecraft.world.level.block.TrapDoorBlock || block instanceof net.minecraft.world.level.block.CropBlock || block instanceof net.minecraft.world.level.block.BaseRailBlock
				|| block instanceof net.minecraft.world.level.block.LanternBlock || block instanceof net.minecraft.world.level.block.CraftingTableBlock || state.is(BlockTags.PLANKS) || state.is(BlockTags.WOOL)) return true;
		String name = describe(state);
		return name.contains("glass") || name.contains("brick") || name.contains("cobble") || name.contains("concrete") || name.contains("polished") || name.contains("smooth_") || name.contains("chiseled") || name.contains("cut_")
				|| name.contains("torch") || name.contains("farmland") || name.contains("hay_block") || name.contains("bookshelf") || name.contains("dirt_path");
	}

	private static long key(int x, int z) { return (long) x << 32 | z & 0xFFFFFFFFL; }

	/** The place is chosen: what stands already, and whether the bag holds the rest. */
	private TickResult check(ServerPlayer player) {
		note = notes(player).stream().filter(old -> old.hash == plan.hash && old.dimension.equals(dimension) && old.at.equals(origin)).findFirst().orElseGet(() -> new Note(dimension, plan.hash, origin));
		note.finished = false;
		boolean begun = !note.done.isEmpty();
		Map<String, Integer> somebodys = new TreeMap<>();
		fromMemory.clear();
		left.clear();
		solidPlan.clear();
		drawn.clear();
		Map<String, Integer> need = new TreeMap<>(), unseen = new TreeMap<>();
		Set<BlockPos> filled = new HashSet<>(), cells = new HashSet<>();
		for (BuildPlan.Cell cell : plan.cells) if (cell.kind() != null) filled.add(origin.offset(cell.offset()));
		for (BuildPlan.Cell cell : plan.cells) {
			BlockPos at = origin.offset(cell.offset());
			cells.add(at);
			if (cell.kind() != null) {
				drawn.add(at);
				total++;
				if (cell.kind().late() == 0) solidPlan.add(at);
				if (at.getY() <= origin.getY() && filled.contains(at.below())) buried.add(at.below());
			}
			Work work = new Work(at, cell.kind());
			if (done(player, work)) {
				if (cell.kind() != null) standing++;
				if (known(player, at) != null && lastSeen.containsKey(at.asLong())) note.done.add(at); else if (cell.kind() != null) fromMemory.add(at);
				continue;
			}
			left.add(work);
			BlockState there = known(player, at);
			if (!begun && there != null && made(there) && notes(player).stream().noneMatch(old -> old.dimension.equals(dimension) && old.done.contains(at))) somebodys.merge(describe(there), 1, Integer::sum);
			if (cell.kind() != null) (known(player, at) == null ? unseen : need).merge(cell.kind().item(), 1, Integer::sum);
		}
		int foreign = somebodys.values().stream().mapToInt(Integer::intValue).sum();
		if (foreign > MAX_FOREIGN && foreign > standing) {
			StringBuilder text = new StringBuilder();
			somebodys.forEach((block, count) -> text.append(text.isEmpty() ? "" : ", ").append(count).append(' ').append(block));
			return fail(player, "BUILD_BLOCKED", "Something somebody built stands there: " + text + ". Nothing was touched; name another place, or have it taken down first");
		}
		// On a building begun before, a cell out of sight may well stand: what it lacks is said when it is looked at.
		if (standing == 0) unseen.forEach((item, count) -> need.merge(item, count, Integer::sum));
		// A fire in its hearth, a chest in a niche: with a wall behind and on both sides, it can only be turned as drawn while the back is open.
		held.clear();
		for (Work work : left) {
			if (work.kind == null || work.kind.look() == null || work.kind.partner() != null || work.kind.late() == 0) continue;
			BlockPos back = work.at.relative(work.kind.look().getOpposite());
			if (!solidPlan.contains(back) || !solidPlan.contains(work.at.relative(work.kind.look().getClockWise())) || !solidPlan.contains(work.at.relative(work.kind.look().getCounterClockWise()))) continue;
			work.early = true;
			held.put(back, work);
			if (solidPlan.contains(back.above())) held.put(back.above(), work);
		}
		Map<BlockPos, Work> furniture = new HashMap<>();
		for (Work work : left) if (work.kind != null && work.kind.late() > 0 && work.kind.late() < 3 && !work.early) furniture.put(work.at, work);
		for (Work work : left) if (work.kind != null && work.kind.late() == 0 && work.kind.small() && furniture.containsKey(work.at.below())) work.after = furniture.get(work.at.below()).kind.late();
		int up = Math.min(MAX_PILLAR, plan.high.getY() - 3);
		TickResult missing = missing(player, need, up > 0 && need.isEmpty() ? 0 : up);
		if (missing != null) return missing;
		for (BlockPos at : BlockPos.betweenClosed(origin.offset(plan.low.getX() - 1, 1, plan.low.getZ() - 1), origin.offset(plan.high.getX() + 1, 3, plan.high.getZ() + 1))) {
			BlockState state = known(player, at);
			if (state == null || !state.is(BlockTags.LEAVES) || cells.contains(at)) continue;
			Work trim = new Work(at.immutable(), null);
			trim.trim = true;
			left.add(trim);
		}
		// A tree that stands in the building is felled, drawn there or not; trunks with no leaves near are somebody's.
		Set<BlockPos> trunks = new HashSet<>(), crown = new HashSet<>();
		for (BlockPos at : BlockPos.betweenClosed(origin.offset(plan.low.getX(), 1, plan.low.getZ()), origin.offset(plan.high))) {
			BlockState state = known(player, at);
			if (state == null) continue;
			if (state.is(BlockTags.LEAVES)) crown.add(at.immutable());
			else if (state.is(BlockTags.LOGS)) trunks.add(at.immutable());
		}
		for (BlockPos at : trunks) if (!cells.contains(at) && crown.stream().anyMatch(leaf -> Math.abs(leaf.getX() - at.getX()) <= 2 && Math.abs(leaf.getZ() - at.getZ()) <= 2)) {
			Work trunk = new Work(at, null);
			trunk.trim = trunk.tree = true;
			left.add(trunk);
		}
		for (BlockPos at : crown) if (!cells.contains(at) && at.getY() > origin.getY() + 3) {
			Work leaf = new Work(at, null);
			leaf.trim = true;
			left.add(leaf);
		}
		// A door that opens onto earth is no door: the two cells before and behind it are dug free.
		for (BuildPlan.Cell cell : plan.cells) {
			if (cell.kind() == null || cell.kind().partner() != Direction.UP || cell.kind().look() == null) continue;
			for (Direction side : List.of(cell.kind().look(), cell.kind().look().getOpposite())) for (int rise = 0; rise < 2; rise++) {
				BlockPos at = origin.offset(cell.offset()).relative(side).above(rise);
				BlockState state = known(player, at);
				if (cells.contains(at) || state != null && (state.canBeReplaced() || !natural(state))) continue;
				Work trim = new Work(at, null);
				trim.trim = true;
				left.add(trim);
			}
		}
		// Only an order that goes ahead takes the place of the last one's memory.
		List<Note> notes = notes(player);
		notes.remove(note);
		notes.add(0, note);
		while (notes.size() > MAX_NOTES) notes.remove(notes.size() - 1);
		for (Tower tower : note.towers) {
			BlockPos feet = player.blockPosition();
			// Stopped on its pillar, it comes down that way first; one it is not on is dug away from beside.
			if (feet.getX() == tower.foot().getX() && feet.getZ() == tower.foot().getZ() && feet.getY() > tower.foot().getY() && feet.getY() <= tower.top().getY()) { pillarFoot = tower.foot(); pillarTop = tower.top().getY(); }
			else takeAway(tower);
		}
		note.towers.clear();
		LOGGER.info("[plan] {} builds {} blocks at {} ({} stand)", name(player), total, xyz(origin), standing);
		phase = pillarFoot != null ? Phase.DESCEND : Phase.WORK;
		return running();
	}

	/** Everything the bag is short of, in one answer; null when it holds it all or a part is asked for. */
	private TickResult missing(ServerPlayer player, Map<String, Integer> need, int up) {
		if (partial || player.isCreative()) return null;
		StringBuilder text = new StringBuilder();
		// Its own pillars, still to be taken down, are in its hands again before they are needed.
		Map<String, Integer> stacked = new HashMap<>();
		int high = 0;
		if (note != null) for (Tower tower : note.towers) for (BlockPos at = tower.foot(); at.getY() < tower.top().getY(); at = at.above()) {
			BlockState state = known(player, at);
			if (state == null || state.canBeReplaced()) continue;
			stacked.merge(BuiltInRegistries.ITEM.getKey(state.getBlock().asItem()).toString(), 1, Integer::sum);
			high++;
		}
		up -= high;
		need.forEach((item, count) -> {
			int have = ServerBuildController.carried(player, item) + stacked.getOrDefault(item, 0);
			if (have < count) text.append(text.isEmpty() ? "" : ", ").append(count - have).append(" more ").append(shortName(item)).append(" (").append(have).append(" of ").append(count).append(')');
		});
		// A tall one needs something to stand on; the body takes it away again and has it back.
		if (up > 0 && stepBlock(player, up, need) == null) text.append(text.isEmpty() ? "" : ", ").append(up).append(" dirt or cobblestone to step up on (it gets them back)");
		if (text.isEmpty()) return null;
		StringBuilder all = new StringBuilder();
		need.forEach((item, count) -> all.append(all.isEmpty() ? "" : ", ").append(count).append(' ').append(shortName(item)));
		return fail(player, "BUILD_SHORT", "Short of " + text + ". It takes " + all + ". Nothing was touched; partial:true builds what the bag allows");
	}

	// The work from one spot

	private TickResult work(ServerPlayer player, long now) {
		if (current != null) return workCell(player, now);
		if (lookAt != null) {
			boolean on = ServerLookController.turnToward(player, Vec3.atCenterOf(lookAt));
			if (on && ++lookTicks > 1 || ++currentTicks > 15) { lookAt = null; lookTicks = 0; currentTicks = 0; }
			return running();
		}
		if (!player.onGround()) return running();
		if (!props.isEmpty()) releaseProps();
		// Doors close the way in: what found no spot before is tried again first.
		boolean onlyDoors = left.stream().allMatch(work -> work.kind != null && work.kind.late() == 3);
		if (left.isEmpty() || onlyDoors && !failed.isEmpty() && retriedAt != placed + opened) {
			if (pillarFoot != null) { phase = Phase.DESCEND; return running(); }
			if (!failed.isEmpty() && retriedAt != placed + opened) {
				// Blocks placed since may hold up what found no hold before.
				retriedAt = placed + opened;
				if (proppedAt != placed) { proppedAt = placed; propped.clear(); }
				for (Work work : failed) work.tries = 0;
				List<Work> again = List.copyOf(failed);
				failed.clear();
				left.addAll(again);
				for (Work work : again) if (work.kind != null) clearRound(player, work);
				triedSpots.clear();
				newSpot();
				return running();
			}
			if (!towers.isEmpty()) { search = null; phase = Phase.SEARCH; return running(); }
			return finish(player);
		}
		if (pillarFoot == null && towers.isEmpty() && dropUnsupplied(player)) return running();
		List<Work> active = active(player);
		if (uncover(active) || foot(player, active)) return running();
		TickResult here = workHere(player, active);
		if (here != null) return here;
		if (activeStage == 0 && active.stream().allMatch(work -> work.trim && work.own)) {
			// Nothing but its own leftovers to fetch elsewhere: what can be laid from here goes in before it leaves, but nothing that would hide one of them.
			List<Work> due = active(player, true);
			due.removeIf(work -> left.stream().anyMatch(own -> own.trim && own.own && Math.abs(own.at.getX() - work.at.getX()) <= 1 && Math.abs(own.at.getY() - work.at.getY()) <= 1 && Math.abs(own.at.getZ() - work.at.getZ()) <= 1));
			// What the bag is out of waits for the leftovers that hold it.
			if (!player.isCreative()) due.removeIf(work -> work.kind != null && ServerBuildController.carried(player, work.kind.item()) == 0);
			here = activeStage == 0 || activeStage > 3 ? null : workHere(player, due);
			if (here != null) return here;
		}
		search = null;
		phase = Phase.SEARCH;
		trace(player, "looks for a spot, " + active.size() + " cells due, " + stuckHere.size() + " stuck here");
		return running();
	}

	/** Takes up the next of these cells that can be worked from where the body stands; null when there is none. */
	private TickResult workHere(ServerPlayer player, List<Work> active) {
		Vec3 eye = player.getEyePosition();
		double reach = player.blockInteractionRange();
		List<Work> near = new ArrayList<>();
		boolean changed = false;
		for (Work work : active) {
			if (Vec3.atCenterOf(work.at).distanceTo(eye) > reach + 0.8D) continue;
			if (done(player, work)) { finished(work, false); changed = true; continue; }
			if (!stuckHere.contains(work.at)) near.add(work);
		}
		if (changed) { left.removeIf(work -> work.why == DONE); return running(); }
		near.sort(Comparator.comparingDouble(work -> order(player, eye, work)));
		int checks = 0;
		for (Work work : near) {
			BlockState state = known(player, work.at);
			if (state == null) {
				if (!lookedHere.add(work.at)) { stuckHere.add(work.at); continue; }
				lookAt = work.at;
				currentTicks = 0;
				return running();
			}
			// Cleared a moment ago: it waits for its turn among those to be laid.
			if (activeStage == 0 && work.kind != null && state.canBeReplaced()) return running();
			if (checks++ >= SIGHT_CHECKS_A_TICK) return running();
			if (!workable(player, eye, work, state)) { stuckHere.add(work.at); continue; }
			current = work;
			click = null;
			currentTicks = 0;
			return running();
		}
		return null;
	}

	/** Tall grass, flowers and thin snow on the ground to be dug, or where a block goes, hide the face to click: they go first. */
	private boolean uncover(List<Work> active) {
		boolean any = false;
		for (Work work : active) {
			if (work.kind == null) continue;
			BlockState in = lastSeen.get(work.at.asLong());
			if (in == null) continue;
			BlockPos plant = in.canBeReplaced() ? work.at : work.at.above();
			BlockState state = plant == work.at ? in : lastSeen.get(plant.asLong());
			if (state == null || state.isAir() || !state.canBeReplaced() || !state.getFluidState().isEmpty() || TravelBuilder.fire(state) || !uncovered.add(plant)) continue;
			Work cover = new Work(plant, null);
			cover.trim = cover.cover = true;
			left.add(cover);
			any = true;
		}
		return any;
	}

	/** A tree beside the building hides where a block goes, or the spot to lay it from: before that cell is tried again its leaves near there are cut. */
	private void clearRound(ServerPlayer player, Work work) {
		BlockPos middle = work.kind.look() == null ? work.at : work.at.relative(work.kind.look().getOpposite());
		for (BlockPos at : BlockPos.betweenClosed(middle.offset(-2, -3, -2), middle.offset(2, 1, 2))) {
			BlockState state = known(player, at);
			if (state == null || !state.is(BlockTags.LEAVES) || drawn.contains(at) || state.getValue(net.minecraft.world.level.block.LeavesBlock.PERSISTENT) || !again(cutRound, at)) continue;
			Work leaf = new Work(at.immutable(), null);
			leaf.trim = true;
			left.add(leaf);
		}
	}

	private boolean again(Map<BlockPos, Integer> cut, BlockPos at) {
		Integer last = cut.put(at.immutable(), placed);
		return last == null || last != placed;
	}

	/** Where the ground drops away under a door, a carpet or a post and nothing is drawn there, a block of its own goes in; under a post it comes away again. */
	private boolean foot(ServerPlayer player, List<Work> active) {
		boolean any = false;
		for (Work work : active) {
			BlockPos under = work.at.below();
			if (work.kind == null || work.prop || drawn.contains(under)) continue;
			boolean post = !work.kind.needsFloor();
			if (post && (props.size() >= MAX_PROPS || props.containsKey(under) || propped.contains(work.at) || !postInTheAir(player, work))) continue;
			BlockState state = lastSeen.get(under.asLong());
			if (state == null || !state.canBeReplaced() || footed.contains(under)) continue;
			String item = stepBlock(player, 1, null);
			if (item == null) return any;
			Work foot = new Work(under, BuildPlan.plain(item));
			foot.prop = true;
			// Under a post it comes away once that stands.
			if (post) { propped.add(work.at); props.put(under, work); }
			else footed.add(under);
			left.add(foot);
			trace(player, "puts a floor at " + xyz(under) + " under " + xyz(work.at));
			any = true;
		}
		return any;
	}

	/** A post is laid on what is under it: with nothing there, nothing over it to hang from, and ground beside that place to begin on. */
	private boolean postInTheAir(ServerPlayer player, Work work) {
		if (work.kind.late() != 0 || !work.kind.from(Direction.DOWN)) return false;
		for (Direction side : Direction.Plane.HORIZONTAL) if (work.kind.from(side)) return false;
		if (holds(player, work.at.above(), null)) return false;
		for (Direction side : Direction.values()) if (side != Direction.UP && holds(player, work.at.below().relative(side), null)) return true;
		return false;
	}

	/** Nothing drawn or grown gives these cells a face to click: a block of its own is set beside one, and comes away after. */
	private boolean prop(ServerPlayer player, List<Work> active) {
		String item = stepBlock(player, 1, null);
		if (item == null || props.size() >= MAX_PROPS) return false;
		for (Work work : active) {
			if (work.kind == null || work.prop || digs(player, work) || propped.contains(work.at)) continue;
			Boolean top = work.kind.top();
			BlockPos spot = null;
			boolean held = false;
			for (Direction side : Direction.values()) {
				if (!work.kind.from(side) || top != null && side.getAxis().isVertical() && top != (side == Direction.UP)) continue;
				BlockPos beside = work.at.relative(side);
				if (holds(player, beside, null)) { held = true; break; }
				BlockState state = known(player, beside);
				if (spot != null || state == null || !state.canBeReplaced() || !state.getFluidState().isEmpty() || props.containsKey(beside)) continue;
				for (Direction next : Direction.values()) if (holds(player, beside.relative(next), null)) { spot = beside; break; }
			}
			if (held || spot == null) continue;
			propped.add(work.at);
			Work prop = new Work(spot, BuildPlan.plain(item));
			prop.prop = true;
			props.put(spot, work);
			left.add(prop);
			trace(player, "props " + xyz(work.at) + " with one at " + xyz(spot));
			return true;
		}
		return false;
	}

	/** Shut in on all sides, a cell is reached as anyone would: one laid block beside it comes out, and goes back in after it. */
	private boolean reopen(ServerPlayer player, List<Work> active) {
		for (Work work : active) {
			if (work.kind == null || work.prop || digs(player, work) || reopened.contains(work.at)) continue;
			BlockPos lid = null;
			boolean shutIn = true;
			for (Direction side : List.of(Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST, Direction.DOWN)) {
				BlockPos beside = work.at.relative(side);
				if (known(player, beside) != null && !holds(player, beside, null)) { shutIn = false; break; }
				if (lid == null && side != Direction.DOWN && solidPlan.contains(beside) && note.done.contains(beside) && left.stream().noneMatch(other -> other.at.equals(beside))) lid = beside;
			}
			if (!shutIn || lid == null) continue;
			BlockPos out = lid;
			BuildPlan.Cell cell = plan.cells.stream().filter(one -> one.kind() != null && origin.offset(one.offset()).equals(out)).findFirst().orElse(null);
			if (cell == null) continue;
			reopened.add(work.at);
			Work open = new Work(out, null);
			open.trim = open.tree = true;
			left.add(open);
			left.add(new Work(out, cell.kind()));
			held.put(out, work);
			standing--;
			trace(player, "takes out " + xyz(out) + " to reach " + xyz(work.at));
			return true;
		}
		return false;
	}

	/** A prop whose block stands, or was given up, comes away: by the drawn block that goes there, or by itself. */
	private void releaseProps() {
		for (BlockPos at : List.copyOf(props.keySet())) {
			if (left.contains(props.get(at))) continue;
			props.remove(at);
			left.removeIf(work -> work.prop && work.at.equals(at));
			if (left.stream().anyMatch(work -> work.at.equals(at))) continue;
			Work away = new Work(at, null);
			away.trim = away.own = true;
			left.add(away);
		}
	}

	/** Cells whose block the bag no longer holds are not looked for: the end names them. */
	private boolean dropUnsupplied(ServerPlayer player) {
		if (player.isCreative()) return false;
		Map<String, Boolean> none = new HashMap<>();
		boolean any = false;
		for (Work work : List.copyOf(left)) {
			if (work.kind == null || !none.computeIfAbsent(work.kind.item(), item -> ServerBuildController.carried(player, item) == 0 && !inLeftovers(player, item)) || done(player, work)) continue;
			work.why = "no " + shortName(work.kind.item()) + " left";
			drop(work);
			any = true;
		}
		return any;
	}

	/** Whether a block of its own that still stands, and is still to be taken away, gives this item back. */
	private boolean inLeftovers(ServerPlayer player, String item) {
		for (Work work : left) {
			if (!work.trim || !work.own) continue;
			BlockState state = known(player, work.at);
			if (state != null && !state.canBeReplaced() && BuiltInRegistries.ITEM.getKey(state.getBlock().asItem()).toString().equals(item)) return true;
		}
		return false;
	}

	/** The room of a pillar it left standing: its way down, so nothing goes in there while it stands. */
	private boolean wayDown(BlockPos at) {
		for (Tower tower : towers) if (at.getX() == tower.foot().getX() && at.getZ() == tower.foot().getZ() && at.getY() >= tower.foot().getY() && at.getY() <= tower.top().getY() + 1) return true;
		return false;
	}

	/** Openings first, from the top; then what stands by itself, lowest layers first; then what hangs on it; doors last. */
	private List<Work> active(ServerPlayer player) { return active(player, false); }

	private List<Work> active(ServerPlayer player, boolean pastOwn) {
		int stage = Integer.MAX_VALUE, edge = 0;
		for (Work work : left) {
			if (waits(work) || pastOwn && work.trim && work.own) continue;
			int at = stage(work);
			if (at > stage) continue;
			int y = at == 0 ? -work.at.getY() : work.at.getY();
			edge = at < stage ? y : Math.min(edge, y);
			stage = at;
		}
		// A floor is laid whole before anything stands on it: walls would hide what is left of it.
		activeStage = stage;
		int layers = stage == 1 && edge <= origin.getY() ? 0 : LAYERS_AT_ONCE;
		List<Work> out = new ArrayList<>();
		for (Work work : left) if (!waits(work) && !(pastOwn && work.trim && work.own) && stage(work) == stage && (stage == 0 ? -work.at.getY() : work.at.getY()) <= edge + layers) out.add(work);
		if (stage != 1 || edge <= origin.getY()) return out;
		Map<BlockPos, Work> due = new HashMap<>();
		for (Work work : left) if (work.kind != null && !work.prop && work.kind.late() == 0 && work.after == 0 && work.at.getY() > origin.getY()) due.put(work.at, work);
		Map<BlockPos, Boolean> cache = new HashMap<>();
		List<Work> free = new ArrayList<>();
		for (Work work : out) if (work.prop || !buries(player, work, due, cache) && !overOpenWork(player, work, due, cache)) free.add(work);
		// Two that would each shut in the other: one of them goes first after all.
		return free.isEmpty() ? out : free;
	}

	/** Whether right under it, or under its edge, a block can go in now that still waits: a roof laid over a wall that is not up yet hides it. */
	private boolean overOpenWork(ServerPlayer player, Work work, Map<BlockPos, Work> due, Map<BlockPos, Boolean> cache) {
		for (int down = 1; down <= LAYERS_AT_ONCE; down++) for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) {
			Work under = due.get(work.at.offset(x, -down, z));
			if (under == null) continue;
			for (Direction side : Direction.values()) if (under.kind.from(side) && holds(player, under.at.relative(side), cache)) return true;
		}
		return false;
	}

	/** Whether it would shut in a neighbour that is still to be laid: a corner against a bank goes in before the walls that hide it. */
	private boolean buries(ServerPlayer player, Work work, Map<BlockPos, Work> due, Map<BlockPos, Boolean> cache) {
		for (Direction side : Direction.values()) {
			BlockPos beside = work.at.relative(side);
			if (!due.containsKey(beside)) continue;
			BlockPos over = beside.above();
			boolean open = !over.equals(work.at) && !solidPlan.contains(over) && !holds(player, over, cache);
			for (Direction next : Direction.Plane.HORIZONTAL) {
				BlockPos at = beside.relative(next);
				open |= !at.equals(work.at) && !holds(player, at, cache);
			}
			if (!open) return true;
		}
		return false;
	}

	private boolean waits(Work work) { return work.kind != null && held.containsKey(work.at) && left.contains(held.get(work.at)) || !towers.isEmpty() && wayDown(work.at) || !work.prop && !props.isEmpty() && props.containsKey(work.at); }

	/** What stands in the way above the ground row goes first too, whatever comes there: a trunk or leaves hide the floor. */
	private int stage(Work work) { return work.kind == null || inTheWay(work) ? 0 : work.early ? 1 : 1 + Math.max(work.kind.late(), work.after); }

	private boolean inTheWay(Work work) {
		if (work.kind == null || work.prop || work.at.getY() <= origin.getY() && (!buried.contains(work.at.below()) || note.done.contains(work.at.below()))) return false;
		BlockState state = lastSeen.get(work.at.asLong());
		return state != null && !state.canBeReplaced() && !work.kind.stands(state);
	}

	private double order(ServerPlayer player, Vec3 eye, Work work) {
		Vec3 to = Vec3.atCenterOf(work.at).subtract(eye);
		double turn = Math.abs(net.minecraft.util.Mth.wrapDegrees(Math.toDegrees(Math.atan2(-to.x, to.z)) - player.getYRot()));
		return 3.0D * (work.kind == null ? -work.at.getY() : work.at.getY()) + turn / 30.0D + 0.2D * to.length();
	}

	/** Whether the hand can work this cell from {@code eye}: dig what is in it, or click a face beside it. */
	private boolean workable(ServerPlayer player, Vec3 eye, Work work, BlockState state) {
		if (underfoot(player, work.at)) return false;
		boolean dig = work.kind == null || !state.canBeReplaced();
		// At the very end of the arm's reach the dig starts and never gets done.
		if (dig) return TargetSightline.block(player.level(), CollisionContext.of(player), eye, work.at, player.blockInteractionRange() - 0.3D, null) != null;
		if (player.getBoundingBox().intersects(new AABB(work.at)) || !turnsAsDrawn(eye, work)) return false;
		return sees(player, eye, work);
	}

	/** Stairs and the like come out the way the body looks, so it has to stand on the right side of the cell. */
	private static boolean turnsAsDrawn(Vec3 eye, Work work) {
		if (work.kind == null || work.kind.look() == null) return true;
		double x = work.at.getX() + 0.5D - eye.x, z = work.at.getZ() + 0.5D - eye.z;
		double along = x * work.kind.look().getStepX() + z * work.kind.look().getStepZ();
		// The look goes to a face, not to the middle: a little room to both sides, and all of it where any point of the face will do.
		if (work.kind.top() == null) return along > 0.2D && along + 0.4D >= Math.abs(work.kind.look().getStepX() == 0 ? x : z) - 0.4D;
		return along > 0.2D && along * 1.15D >= Math.abs(work.kind.look().getStepX() == 0 ? x : z);
	}

	/** A trapdoor on a floor or ceiling turns its back to where the body looks. */
	private static boolean turns(Vec3 eye, Work work, Direction side) {
		Direction way = work.kind.lookAt(side);
		return way == null || Direction.getApproximateNearest(work.at.getX() + 0.5D - eye.x, 0.0D, work.at.getZ() + 0.5D - eye.z) == way;
	}

	/** The block the body stands on, or one of the pillar under it. */
	private boolean underfoot(ServerPlayer player, BlockPos at) {
		if (at.equals(player.getOnPos())) return true;
		return pillarFoot != null && at.getX() == pillarFoot.getX() && at.getZ() == pillarFoot.getZ() && at.getY() >= pillarFoot.getY() && at.getY() < player.getY();
	}

	private boolean sees(ServerPlayer player, Vec3 eye, Work work) {
		BlockPos cell = work.at;
		Boolean top = work.kind == null ? null : work.kind.top();
		double reach = player.blockInteractionRange() - 0.2D;
		// The hand places only into a cell the eye looks into, not one it sees a sliver of.
		if (work.kind != null && !ObservationVisibility.wouldSee(player, eye, cell)) return false;
		for (Direction side : Direction.values()) {
			if (work.kind != null && (!work.kind.from(side) || !turns(eye, work, side))) continue;
			BlockPos support = cell.relative(side);
			if (top != null) {
				// The clicked half of a side decides the half that stands; a floor gives the lower one, a ceiling the upper.
				if (side.getAxis().isVertical() ? top == (side == Direction.UP) && holds(player, support, null)
						&& TargetSightline.block(player.level(), CollisionContext.of(player), eye, support, reach, side.getOpposite()) != null
						: holds(player, support, null) && halfPoint(player, eye, support, side.getOpposite(), top, null, reach) != null) return true;
				continue;
			}
			if (holds(player, support, null) && TargetSightline.block(player.level(), CollisionContext.of(player), eye, support, reach, side.getOpposite()) != null) return true;
		}
		return false;
	}

	/** A point in the upper or lower half of {@code face} of {@code support} that the eye meets first, best one it meets looking {@code look}; null when none is in sight. */
	public static Vec3 halfPoint(ServerPlayer player, Vec3 eye, BlockPos support, Direction face, boolean top, Direction look, double reach) {
		Vec3 any = null;
		for (double up : new double[] { 0.75D, 0.6D, 0.9D }) for (double along : new double[] { 0.5D, 0.2D, 0.8D, 0.06D, 0.94D }) {
			double y = top ? up : 1.0D - up;
			Vec3 point = new Vec3(support.getX() + (face.getAxis() == Direction.Axis.X ? face.getStepX() > 0 ? 1.0D : 0.0D : along), support.getY() + y,
					support.getZ() + (face.getAxis() == Direction.Axis.Z ? face.getStepZ() > 0 ? 1.0D : 0.0D : along));
			if (point.distanceTo(eye) > reach) continue;
			var hit = player.level().clip(new net.minecraft.world.level.ClipContext(eye, point.add(point.subtract(eye).normalize().scale(0.05D)),
					net.minecraft.world.level.ClipContext.Block.OUTLINE, net.minecraft.world.level.ClipContext.Fluid.NONE, CollisionContext.of(player)));
			if (hit.getType() == net.minecraft.world.phys.HitResult.Type.BLOCK && hit.getBlockPos().equals(support) && hit.getDirection() == face
					&& (hit.getLocation().y - support.getY() > 0.5D) == top) {
				if (look == null || Direction.getApproximateNearest(point.x - eye.x, 0.0D, point.z - eye.z) == look) return hit.getLocation();
				if (any == null) any = hit.getLocation();
			}
		}
		return any;
	}

	/** A block to click against, as last seen. */
	private boolean holds(ServerPlayer player, BlockPos at, Map<BlockPos, Boolean> cache) {
		if (cache != null) return cache.computeIfAbsent(at, key -> holds(player, key, null));
		BlockState state = known(player, at);
		return state != null && !state.canBeReplaced() && state.getFluidState().isEmpty() && !state.getCollisionShape(player.level(), at).isEmpty();
	}

	private TickResult workCell(ServerPlayer player, long now) {
		Work work = current;
		BlockState state = known(player, work.at);
		if (state != null && done(player, work)) { finished(work, false); left.remove(work); current = null; return running(); }
		if (state == null) return giveUpHere(player, work, "it went out of sight");
		if (work.kind == null ? !state.getFluidState().isEmpty() : false) {
			// Water in a cell to open is left as it is: there is nothing to dig.
			work.why = describe(state) + " stands in it";
			return drop(work);
		}
		// Not seen before, and somebody's after all.
		if (work.trim && !work.own && !work.tree && !natural(state) && !state.is(BlockTags.LEAVES) && !state.canBeReplaced()) return drop(work);
		if (work.kind == null || !state.canBeReplaced()) {
			String kept = TravelBuilder.unmineable(state);
			if (kept != null) { work.why = "not taken away: " + kept; return drop(work); }
			try {
				childFor = work;
				child = hands.clear(player, work.at, Math.min(DIG_TIMEOUT_MS, Math.max(1L, deadline - now)));
			} catch (AgentDomainException refused) {
				child = null;
				if (work.kind == null && "TARGET_AIR".equals(refused.code())) { finished(work, false); left.remove(work); current = null; return running(); }
				if ("TARGET_NOT_VISIBLE".equals(refused.code()) && currentTicks++ < 10) { ServerLookController.turnToward(player, Vec3.atCenterOf(work.at)); return running(); }
				return giveUpHere(player, work, refused.code() + " " + refused.getMessage());
			}
			return running();
		}
		if (!player.isCreative() && ServerBuildController.carried(player, work.kind.item()) == 0) {
			String none = "no " + shortName(work.kind.item()) + " left";
			// Some of it may be in the pillar under the feet, or in one still to be fetched.
			if (pillarFoot != null || !towers.isEmpty() || inLeftovers(player, work.kind.item())) return giveUpHere(player, work, none);
			work.why = none;
			return drop(work);
		}
		if (player.getBoundingBox().intersects(new AABB(work.at))) return giveUpHere(player, work, "the body stands in it");
		if (shutsIn(player, work)) return giveUpHere(player, work, "it would shut the body in");
		if (++currentTicks > 40) return giveUpHere(player, work, work.why.isEmpty() ? "the click never landed" : work.why);
		if (click == null) {
			try {
				click = hands.aim(player, work.at, work.kind.item(), work.kind.desired());
			} catch (AgentDomainException refused) {
				return giveUpHere(player, work, refused.code() + " " + refused.getMessage());
			}
		}
		if (!ServerLookController.turnToward(player, click.look())) return running();
		String why;
		try {
			why = hands.place(player, work.at, click.face(), work.kind.item(), work.kind.desired());
		} catch (AgentDomainException refused) {
			why = refused.code() + " " + refused.getMessage();
		}
		click = null;
		if (why == null) {
			trace(player, "placed " + xyz(work.at) + " " + work.kind.item());
			finished(work, true);
			laidAs = player.level().getBlockState(work.at);
			left.remove(work);
			current = null;
			pause = 2;
			return running();
		}
		if (why.equals(work.why) && ++sameLuck >= 3) { sameLuck = 0; return giveUpHere(player, work, why); }
		if (!why.equals(work.why)) sameLuck = 0;
		work.why = why;
		trace(player, "no luck " + xyz(work.at) + ": " + why);
		pause = 3;
		return running();
	}

	/** Whether this block would stand in the only way from here down or out: to a pillar it left, else to the ground beside the plan. */
	private boolean shutsIn(ServerPlayer player, Work work) {
		if (pillarFoot != null || work.prop || work.kind.partner() == Direction.UP || work.kind.passable()) return false;
		BlockPos feet = player.blockPosition();
		if (!feet.equals(wayFrom)) { wayFrom = feet.immutable(); wayOut = wayOut(player, feet, null); }
		boolean on = false;
		for (BlockPos at : wayOut) if (work.at.getX() == at.getX() && work.at.getZ() == at.getZ() && work.at.getY() >= at.getY() && work.at.getY() <= at.getY() + 2) { on = true; break; }
		if (!on) return false;
		List<BlockPos> round = wayOut(player, feet, work.at);
		if (round.isEmpty()) return true;
		wayOut = round;
		return false;
	}

	/** On earth that lies on earth, not on a pillar, a wall or a tree. */
	private boolean onGround(ServerPlayer player, BlockPos at) {
		BlockState below = known(player, at.below()), under = known(player, at.below(2));
		return below != null && natural(below) && (at.getY() <= origin.getY() + 1 || under == null || natural(under));
	}

	/** The spots from {@code feet} to a pillar's top or out of the plan's box, with a block thought into {@code shut}; empty when there is no such way. */
	private List<BlockPos> wayOut(ServerPlayer player, BlockPos feet, BlockPos shut) {
		this.shut = shut;
		try {
			BlockPos low = origin.offset(plan.low), high = origin.offset(plan.high);
			ArrayDeque<Node> open = new ArrayDeque<>(List.of(new Node(feet.immutable(), 0.0D, null)));
			Set<BlockPos> seen = new HashSet<>(List.of(feet.immutable()));
			while (!open.isEmpty() && seen.size() < WAY_NODES) {
				Node node = open.poll();
				BlockPos at = node.at();
				boolean beside = (at.getX() < low.getX() || at.getX() > high.getX() || at.getZ() < low.getZ() || at.getZ() > high.getZ()) && onGround(player, at);
				if (beside || towers.stream().anyMatch(tower -> tower.top().equals(at))) {
					List<BlockPos> way = new ArrayList<>();
					for (Node back = node; back != null; back = back.from()) way.add(back.at());
					return way;
				}
				for (Direction side : Direction.Plane.HORIZONTAL) { BlockPos to = step(player, at, side); if (to != null && seen.add(to)) open.add(new Node(to, 0.0D, node)); }
				for (BlockPos to : List.of(at.above(), at.below()))
					if ((climbable(player, at) || climbable(player, to)) && open(player, to) && open(player, to.above()) && seen.add(to)) open.add(new Node(to, 0.0D, node));
			}
			return List.of();
		} finally {
			this.shut = null;
		}
	}

	/** Not from this spot; after three spots the cell waits for the end. */
	private TickResult giveUpHere(ServerPlayer player, Work work, String why) {
		if (TRACE) LOGGER.info("[plan-trace] t{} not from here {} {}: {}", tick, xyz(work.at), work.kind == null ? "open" : work.kind.item(), why);
		work.why = why;
		stuckHere.add(work.at);
		current = null;
		// A sheep on the spot walks on: that cell is not to blame, and must not be walled over.
		if (work.waited < ANIMAL_WAITS && animalInTheWay(player, work, why)) { work.waited++; pause = ANIMAL_PAUSE; return running(); }
		if (++work.tries >= CELL_TRIES) return drop(work);
		return running();
	}

	private static final int ANIMAL_WAITS = 12, ANIMAL_PAUSE = 30;

	private static boolean animalInTheWay(ServerPlayer player, Work work, String why) {
		if (why.startsWith("TARGET_NOT_VISIBLE") && why.contains(" is in the way") && !why.contains(" at ")) return true;
		return !player.level().getEntities(player, new AABB(work.at), entity -> entity instanceof net.minecraft.world.entity.LivingEntity).isEmpty();
	}

	private TickResult drop(Work work) {
		current = null;
		left.remove(work);
		if (work.own) stillThere.add(work.at);
		// A plant in the cell itself was out of sight from there: from another spot it is tried again.
		if (work.cover && coverTries.merge(work.at, 1, Integer::sum) < CELL_TRIES + 1) uncovered.remove(work.at);
		if (work.prop) props.remove(work.at);
		else if (!work.trim) failed.add(work);
		return running();
	}

	private static final String DONE = "done";
	private static final int MAX_LOOKS_A_CELL = 4, MAX_LOOKS = 8, WAYS_BACK_CHECKED = 4, WAYS_BACK_A_TICK = 2, MAX_JUMPS = 8;
	private static final double LOOK_RANGE = 14.0D;
	/** Props waiting at once: more of them without one that found a spot means it is the spot that lacks. */
	private static final int MAX_PROPS = 4;

	private void finished(Work work, boolean byHand) {
		work.why = DONE;
		if (work.kind != null && !work.prop) {
			standing++;
			if (byHand) { placed++; laid = work.at; laidAt = tick; }
			note.done.add(work.at);
		} else if (work.kind == null && !work.trim) note.done.add(work.at);
		triedSpots.clear();
		unreachable.clear();
		blocked.clear();
		leaned.clear();
		barren = 0;
		// A block more may be the hold another cell lacked.
		stuckHere.clear();
	}

	private void newSpot() {
		wayFrom = null;
		stuckHere.clear();
		lookedHere.clear();
		current = null;
		lookAt = null;
	}

	private boolean done(ServerPlayer player, Work work) {
		BlockState state = known(player, work.at);
		if (state == null) return !work.trim && note.done.contains(work.at);
		if (work.kind != null) {
			boolean stands = work.kind.stands(state);
			if (!stands) note.done.remove(work.at);
			return stands;
		}
		if (state.isAir()) return true;
		if (work.cover) return false;
		// The upper half of the plan's own door and the head of its bed belong there; so does what a plant or torch leaves open.
		return partnerAt(player, work.at, state);
	}

	private boolean partnerAt(ServerPlayer player, BlockPos at, BlockState state) {
		if (state.getCollisionShape(player.level(), at).isEmpty() && state.getFluidState().isEmpty()) return state.canBeReplaced();
		for (BuildPlan.Cell cell : plan.cells) {
			if (cell.kind() != null && cell.kind().partner() != null && origin.offset(cell.offset()).relative(cell.kind().partner()).equals(at)
					&& BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString().equals(cell.kind().block())) return true;
		}
		return false;
	}

	// Where to stand next

	private record Node(BlockPos at, double walked, Node from) { }

	private static final class Search {
		final ArrayDeque<Node> open = new ArrayDeque<>();
		final Set<BlockPos> seen = new HashSet<>();
		final List<Node> spots = new ArrayList<>();
		final Map<BlockPos, Boolean> holds = new HashMap<>(), leads = new HashMap<>();
		List<Work> active = List.of();
		BlockPos best;
		double bestScore;
		int next, pillarNext;
		boolean pillars, allOpen;
		int bestHeight, roofNext, lowest = Integer.MIN_VALUE;
		final Map<BlockPos, Double> roofs = new HashMap<>();
	}

	/** Finds the spots it can walk to from the seen ground, a few a tick; true once it has them all. */
	private boolean spread(ServerPlayer player, Search s, long until) {
		for (int i = 0; i < NODES_A_TICK && !s.open.isEmpty() && System.nanoTime() < until; i++) {
			Node node = s.open.poll();
			if (!hangs(player, node.at()) && (node.walked() == 0.0D || standable(player, node.at()))) s.spots.add(node);
			if (s.spots.size() >= WALKABLE_NODES) { s.open.clear(); break; }
			for (Direction way : Direction.Plane.HORIZONTAL) {
				BlockPos to = step(player, node.at(), way);
				if (to != null && !blocked.contains(to) && to.getY() >= s.lowest && inBounds(player, to) && s.seen.add(to)) s.open.add(new Node(to, node.walked() + 1.0D + 0.5D * Math.abs(to.getY() - node.at().getY()), node));
			}
			// Up and down a ladder.
			for (BlockPos to : List.of(node.at().above(), node.at().below())) {
				if (!climbable(player, node.at()) && !climbable(player, to) || !open(player, to) || !open(player, to.above())) continue;
				if (to.getY() >= s.lowest && inBounds(player, to) && s.seen.add(to)) s.open.add(new Node(to, node.walked() + 2.0D, node));
			}
		}
		return s.open.isEmpty();
	}

	private TickResult searchTick(ServerPlayer player, long now) {
		long until = System.nanoTime() + SEARCH_NANOS_A_TICK;
		if (search == null) {
			boolean allOpen = triedSpots.isEmpty() || triedSpots.size() == 1 && triedSpots.contains(player.blockPosition());
			triedSpots.add(player.blockPosition().immutable());
			search = new Search();
			search.active = active(player);
			search.allOpen = allOpen && unreachable.isEmpty();
			BlockPos feet = player.blockPosition().immutable();
			search.open.add(new Node(feet, 0.0D, null));
			search.seen.add(feet);
			// From its pillar the body looks for a wall or roof to step onto; the ground is searched once it is down again.
			if (pillarFoot != null) search.lowest = feet.getY() - 1;
		}
		Search s = search;
		if (!spread(player, s, until)) return running();
		if (s.active.isEmpty()) {
			if (climbDown(player, s, now)) return running();
			List.copyOf(towers).forEach(this::takeAway);
			towers.clear();
			search = null;
			phase = Phase.WORK;
			return running();
		}
		if (barren >= MAX_BARREN_WALKS && pillarFoot == null) return freeWay(player, s, now) ? running() : giveUpNearest(player);
		if (!s.pillars) {
			for (int i = 0; i < NODES_A_TICK && s.next < s.spots.size() && System.nanoTime() < until; i++) {
				Node node = s.spots.get(s.next++);
				if (triedSpots.contains(node.at())) continue;
				// Nearest first: no farther spot can beat this score any more.
				if (30.0D / (3.0D + node.walked()) <= s.bestScore) { s.next = s.spots.size(); break; }
				double score = reached(player, node.at(), eyeAt(player, node.at()), s) / (3.0D + node.walked());
				if (score > s.bestScore) { s.bestScore = score; s.best = node.at(); }
			}
			if (s.next < s.spots.size()) return running();
			if (pillarFoot == null && s.best == null && lean(player, s, now)) return running();
			if (pillarFoot != null) {
				if (s.best == null || barren >= MAX_BARREN_WALKS) { search = null; phase = Phase.DESCEND; return running(); }
				towers.add(new Tower(pillarFoot, player.blockPosition().immutable()));
				pillarFoot = null;
			}
			// Down a drop it could not climb again, off a wall or roof with no pillar there: not that way.
			if (s.best != null && wayOut(player, s.best, null).isEmpty() && !wayOut(player, player.blockPosition(), null).isEmpty()) {
				trace(player, "no way back from " + xyz(s.best));
				triedSpots.add(s.best);
				unreachable.add(s.best);
				s.best = null;
				s.bestScore = 0.0D;
				s.next = 0;
				return running();
			}
			if (s.best != null) return walkTo(player, s.best, now);
			// Leaves and plants beside the plan are not worth a pillar.
			if (s.active.stream().allMatch(work -> work.trim && !work.own)) {
				s.active.forEach(this::drop);
				search = null;
				phase = Phase.WORK;
				newSpot();
				return running();
			}
			s.pillars = true;
		}
		for (int i = 0; i < NODES_A_TICK && s.pillarNext < s.spots.size() && System.nanoTime() < until; i++) pillarAt(player, s.spots.get(s.pillarNext++), s);
		if (s.pillarNext < s.spots.size()) return running();
		if (s.best == null && s.roofNext < s.spots.size()) {
			for (int i = 0; i < NODES_A_TICK && s.roofNext < s.spots.size() && System.nanoTime() < until; i++) roofAt(player, s.spots.get(s.roofNext++), s);
			if (s.roofNext < s.spots.size()) return running();
		}
		if (s.best != null) return climb(player, s, now);
		// From a roof the rest may only be reached from the ground.
		if (climbDown(player, s, now)) return running();
		// Nothing in reach of any known spot. Sight fades in half a minute: look round again before giving cells up.
		if (tick - surveyedAt > SURVEY_AGAIN_TICKS && lookedAgainAt != placed + opened) {
			lookedAgainAt = placed + opened;
			lookOnly = true;
			look = 0;
			search = null;
			phase = Phase.SURVEY;
			triedSpots.clear();
			newSpot();
			return running();
		}
		if (goAndLook(player, s, now)) return running();
		if (bare(player, s.active) || prop(player, s.active) || reopen(player, s.active)) {
			triedSpots.clear();
			search = null;
			phase = Phase.WORK;
			newSpot();
			return running();
		}
		// With no spot ruled out there is none for any of them.
		if (s.allOpen) {
			if (freeWay(player, s, now)) return running();
			for (Work work : List.copyOf(s.active)) { if (work.why.isEmpty()) work.why = noSpot(player, work); drop(work); }
			triedSpots.clear();
			search = null;
			phase = Phase.WORK;
			newSpot();
			return running();
		}
		triedSpots.clear();
		unreachable.clear();
		search = null;
		return running();
	}

	/** The ground round a cell without a spot was never seen, behind the house or below the bank: it walks to the edge of what it knows nearest there and looks round. */
	private boolean goAndLook(ServerPlayer player, Search s, long now) {
		if (pillarFoot != null) return false;
		int asked = 0;
		for (Work work : s.active) {
			if (work.kind == null || lookedFrom.size() >= MAX_LOOKS || wentToLook.getOrDefault(work.at, 0) >= MAX_LOOKS_A_CELL || !groundUnseen(player, work.at)) continue;
			List<BlockPos> edges = new ArrayList<>();
			for (Node node : s.spots) if (node.at().distSqr(work.at) < LOOK_RANGE * LOOK_RANGE && !lookedFrom.contains(node.at()) && !hangs(player, node.at()) && edgeOfSeen(player, node.at())) edges.add(node.at());
			edges.sort(Comparator.comparingDouble(at -> at.distSqr(work.at)));
			BlockPos best = null;
			for (BlockPos at : edges.subList(0, Math.min(WAYS_BACK_CHECKED, edges.size()))) {
				Boolean back = s.leads.get(at);
				if (back == null) {
					// The rest is asked the next tick.
					if (asked++ >= WAYS_BACK_A_TICK) return true;
					s.leads.put(at, back = leadsTo(player, at, player.blockPosition()));
				}
				if (back) { best = at; break; }
			}
			if (best == null) continue;
			wentToLook.merge(work.at, 1, Integer::sum);
			lookedFrom.add(best);
			trace(player, "goes to look from " + xyz(best) + " for " + xyz(work.at));
			// There it looks round before it gives up on anything.
			surveyedAt = tick - SURVEY_AGAIN_TICKS - 1;
			lookedAgainAt = -1;
			if (best.equals(player.blockPosition())) { search = null; return true; }
			walkTo(player, best, now);
			barren--;
			return true;
		}
		return false;
	}

	/**
	 * Before it gives cells up, what shuts it off from them goes: its own pillars, which may stand in a doorway or where the
	 * block goes, and a roof or deck it has no way down from, which it leaves by a short fall.
	 */
	private boolean freeWay(ServerPlayer player, Search s, long now) {
		if (pillarFoot != null) return false;
		if (towers.isEmpty()) return jumpDown(player, s, now);
		// Off a roof the pillar is the way down: it digs that away from under its feet, not from beside.
		if (climbDown(player, s, now)) {
			if (cameDownAt != placed) barren = 0;
			cameDownAt = placed;
			return true;
		}
		// Once for the blocks that stand now: up and down again without one more laid, it gives up as before.
		if (freedAt == placed) return false;
		freedAt = placed;
		trace(player, "takes its " + towers.size() + " pillars away before it gives up");
		List.copyOf(towers).forEach(this::takeAway);
		towers.clear();
		otherWays();
		return true;
	}

	private void otherWays() {
		triedSpots.clear();
		unreachable.clear();
		barren = 0;
		search = null;
		phase = Phase.WORK;
		newSpot();
	}

	/** Off the edge of a roof or deck with no way down, where the fall is one it stands and ground with a way on lies below. */
	private boolean jumpDown(ServerPlayer player, Search s, long now) {
		if (jumps >= MAX_JUMPS || player.getHealth() - ThreatPerception.BUILD_SMALL_FALL < ThreatPerception.BUILD_FALL_HEALTH || !wayOut(player, player.blockPosition(), null).isEmpty()) return false;
		record Edge(BlockPos spot, Direction way, BlockPos land, double cost) { }
		int free = dev.agaminggod.mineagen.client.navigation.LocalPathfinder.MAX_DROP_BLOCKS;
		List<Edge> edges = new ArrayList<>();
		for (Node node : s.spots) {
			if (unreachable.contains(node.at())) continue;
			for (Direction way : Direction.Plane.HORIZONTAL) {
				BlockPos out = node.at().relative(way);
				if (!open(player, out) || !open(player, out.above())) continue;
				for (int down = 1; down <= free + (int) ThreatPerception.BUILD_SMALL_FALL; down++) {
					BlockPos land = out.below(down);
					if (standable(player, land)) { if (down > free) edges.add(new Edge(node.at(), way, land, 4.0D * down + node.walked())); break; }
					if (!open(player, land)) break;
				}
			}
		}
		edges.sort(Comparator.comparingDouble(Edge::cost));
		for (Edge edge : edges.subList(0, Math.min(WAYS_BACK_CHECKED, edges.size()))) {
			if (wayOut(player, edge.land(), null).isEmpty()) continue;
			jumps++;
			if (!edge.spot().equals(player.blockPosition())) { walkTo(player, edge.spot(), now); return true; }
			trace(player, "steps off " + edge.way().getSerializedName() + " down to " + xyz(edge.land()));
			otherWays();
			childFor = null;
			child = EdgeLean.over(edge.spot(), edge.way());
			return true;
		}
		return false;
	}

	/** Whether beside this cell, outside the plan, the ground to stand or step up on was never seen. */
	private boolean groundUnseen(ServerPlayer player, BlockPos at) {
		BlockPos low = origin.offset(plan.low), high = origin.offset(plan.high);
		for (int x = -2; x <= 2; x++) for (int z = -2; z <= 2; z++) {
			BlockPos over = at.offset(x, 0, z);
			if (over.getX() >= low.getX() && over.getX() <= high.getX() && over.getZ() >= low.getZ() && over.getZ() <= high.getZ()) continue;
			for (int down = 0; down <= MAX_PILLAR + 1; down++) {
				BlockState state = known(player, over.below(down));
				if (state == null) return true;
				if (!state.getCollisionShape(player.level(), over.below(down)).isEmpty()) break;
			}
		}
		return false;
	}

	/** Whether steps lead from one spot to another: down a bank it can go where it cannot come up again. */
	private boolean leadsTo(ServerPlayer player, BlockPos from, BlockPos to) {
		ArrayDeque<BlockPos> open = new ArrayDeque<>(List.of(from));
		Set<BlockPos> seen = new HashSet<>(open);
		while (!open.isEmpty() && seen.size() < WAY_NODES) {
			BlockPos at = open.poll();
			if (at.equals(to)) return true;
			for (Direction side : Direction.Plane.HORIZONTAL) { BlockPos next = step(player, at, side); if (next != null && inBounds(player, next) && seen.add(next)) open.add(next); }
			for (BlockPos next : List.of(at.above(), at.below()))
				if ((climbable(player, at) || climbable(player, next)) && open(player, next) && open(player, next.above()) && seen.add(next)) open.add(next);
		}
		return false;
	}

	/** A spot with a cell beside it, or the ground of that cell, that was never seen. */
	private boolean edgeOfSeen(ServerPlayer player, BlockPos at) {
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockPos beside = at.relative(side);
			if (!inBounds(player, beside)) continue;
			if (known(player, beside) == null) return true;
			for (int down = 0; down <= 3 && open(player, beside.below(down)); down++) if (known(player, beside.below(down + 1)) == null) return true;
		}
		return false;
	}

	private String noSpot(ServerPlayer player, Work work) { return known(player, work.at) == null ? "never seen" : "no spot in reach has a face to click for it"; }

	/** One cell a time: the rest may still have a spot once the tried ones are open again. */
	private TickResult giveUpNearest(ServerPlayer player) {
		List<Work> active = search.active;
		search = null;
		phase = Phase.WORK;
		barren = Math.min(barren, MAX_BARREN_WALKS - 2);
		Vec3 from = player.position();
		Work nearest = active.stream().min(Comparator.comparingDouble(work -> Vec3.atCenterOf(work.at).distanceToSqr(from))).orElse(null);
		if (nearest == null) return running();
		if (nearest.why.isEmpty()) nearest.why = noSpot(player, nearest);
		triedSpots.clear();
		drop(nearest);
		newSpot();
		return running();
	}

	/** How many of the cells due an eye here could work, none unless one of them is truly in sight. */
	private double reached(ServerPlayer player, BlockPos spot, Vec3 eye, Search s) {
		double reach = player.blockInteractionRange() - 0.3D;
		List<Work> near = new ArrayList<>();
		for (Work work : s.active) {
			if (Vec3.atCenterOf(work.at).distanceToSqr(eye) > (reach + 0.4D) * (reach + 0.4D)) continue;
			if (work.at.equals(spot) || work.at.equals(spot.above()) || work.at.equals(spot.below())) continue;
			if (!digs(player, work) && work.kind != null && (!turnsAsDrawn(eye, work) || !turnedTo(player, eye, work, reach, s.holds))) continue;
			near.add(work);
			if (near.size() >= 40) break;
		}
		// A few of them spread over the lot stand for all: a trunk may hide the first ones and not the rest.
		int checks = Math.min(SCORE_CHECKS, near.size()), seen = 0;
		for (int i = 0; i < checks; i++) {
			Work work = near.get(i * near.size() / checks);
			if (known(player, work.at) == null && work.kind == null ? !hidden(player, eye, work.at) : (digs(player, work) ? TargetSightline.block(player.level(), CollisionContext.of(player), eye, work.at, reach, null) != null : sees(player, eye, work))) seen++;
		}
		return seen == 0 ? 0.0D : Math.min(30.0D, near.size() * (double) seen / checks);
	}

	private boolean digs(ServerPlayer player, Work work) {
		BlockState state = known(player, work.at);
		return state != null && (work.kind == null || !state.canBeReplaced());
	}

	/** Geometry only: the eye lies outside a face that borders the cell, in reach of it. */
	/** Whether something already seen stands between the eye and a cell not seen yet. */
	private boolean hidden(ServerPlayer player, Vec3 eye, BlockPos at) {
		var hit = player.level().clip(new net.minecraft.world.level.ClipContext(eye, Vec3.atCenterOf(at), net.minecraft.world.level.ClipContext.Block.OUTLINE, net.minecraft.world.level.ClipContext.Fluid.NONE, CollisionContext.of(player)));
		return hit.getType() == net.minecraft.world.phys.HitResult.Type.BLOCK && !hit.getBlockPos().equals(at) && known(player, hit.getBlockPos()) != null;
	}

	private boolean turnedTo(ServerPlayer player, Vec3 eye, Work work, double reach, Map<BlockPos, Boolean> cache) {
		BlockPos cell = work.at;
		for (Direction side : Direction.values()) {
			if (!work.kind.from(side) || !turns(eye, work, side)) continue;
			double x = cell.getX() + 0.5D + side.getStepX() * 0.5D, y = cell.getY() + 0.5D + side.getStepY() * 0.5D, z = cell.getZ() + 0.5D + side.getStepZ() * 0.5D;
			double outside = (x - eye.x) * side.getStepX() + (y - eye.y) * side.getStepY() + (z - eye.z) * side.getStepZ();
			if (outside > 0.05D && eye.distanceToSqr(x, y, z) <= reach * reach && holds(player, cell.relative(side), cache)) return true;
		}
		return false;
	}

	/** Over an edge the outer side of the last block shows only to one who crouches and leans out: decks, bridges, eaves. */
	private boolean lean(ServerPlayer player, Search s, long now) {
		Map<BlockPos, Work> due = new HashMap<>();
		for (Work work : s.active) if (work.kind != null && !digs(player, work)) due.put(work.at, work);
		if (due.isEmpty()) return false;
		for (Node node : s.spots) for (Direction way : Direction.Plane.HORIZONTAL) {
			BlockPos spot = node.at(), out = spot.relative(way);
			Work work = due.get(out.below());
			if (work == null || leaned.contains(work.at) || unreachable.contains(spot) || !leans(player, spot, way, work, s)) continue;
			if (!spot.equals(player.blockPosition())) { walkTo(player, spot, now); return true; }
			leaned.add(work.at);
			childFor = work;
			leaning = true;
			// Leaned out sideways it stands back a little, to look along the edge.
			Direction look = work.kind.look();
			child = new EdgeLean(spot, way, look == null || look.getAxis() == way.getAxis() ? 0.0D : look.getAxisDirection() == Direction.AxisDirection.POSITIVE ? -EdgeLean.STAND_BACK : EdgeLean.STAND_BACK,
					work.at, work.kind.item(), work.kind.desired(), EdgeLean.OUT, hands);
			trace(player, "leans out " + way.getSerializedName() + " for " + xyz(work.at));
			search = null;
			phase = Phase.WORK;
			return true;
		}
		// A bed or stairs with a wall behind: from the cell beside it, back against that wall, it is still looked at the right way.
		for (Work work : due.values()) {
			if (work.kind.look() == null || leaned.contains(work.at)) continue;
			boolean held = false;
			for (Direction side : Direction.values()) held |= work.kind.from(side) && holds(player, work.at.relative(side), s.holds) && (work.kind.top() == null || !side.getAxis().isVertical() || work.kind.top() == (side == Direction.UP));
			if (!held) continue;
			for (Direction side : List.of(work.kind.look().getClockWise(), work.kind.look().getCounterClockWise())) {
				BlockPos spot = work.at.relative(side);
				if (unreachable.contains(spot) || s.spots.stream().noneMatch(node -> node.at().equals(spot))) continue;
				if (!spot.equals(player.blockPosition())) { walkTo(player, spot, now); return true; }
				leaned.add(work.at);
				childFor = work;
				leaning = true;
				child = new EdgeLean(spot, work.kind.look().getOpposite(), -EdgeLean.BED_SIDE * (side.getStepX() + side.getStepZ()), work.at, work.kind.item(), work.kind.desired(), EdgeLean.STEP_BACK, hands);
				trace(player, "steps back for " + xyz(work.at));
				search = null;
				phase = Phase.WORK;
				return true;
			}
		}
		return false;
	}

	/** Whether the block below and beyond the edge of {@code spot} goes in from there, turned as drawn. */
	private boolean leans(ServerPlayer player, BlockPos spot, Direction way, Work work, Search s) {
		return work.kind.look() != way && work.kind.from(way) && holds(player, spot.below(), s.holds) && open(player, spot.relative(way)) && open(player, spot.relative(way).above());
	}

	/** What grew over or round the cells that found no spot hides them: the earth on top of one is dug, leaves are cut. */
	private boolean bare(ServerPlayer player, List<Work> active) {
		boolean any = false;
		for (Work work : active) {
			BlockPos over = work.at.above();
			BlockState lid = work.kind == null ? null : known(player, over);
			if (lid != null && natural(lid) && !drawn.contains(over) && uncovered.add(over)) {
				Work trim = new Work(over, null);
				trim.trim = true;
				left.add(trim);
				any = true;
			}
			if (work.kind == null || digs(player, work)) continue;
			for (BlockPos at : BlockPos.betweenClosed(work.at.offset(-3, -2, -3), work.at.offset(3, 2, 3))) {
				BlockState state = lastSeen.get(at.asLong());
				if (state == null || !state.is(BlockTags.LEAVES) || drawn.contains(at) || !again(cutBare, at)) continue;
				Work trim = new Work(at.immutable(), null);
				trim.trim = true;
				left.add(trim);
				any = true;
			}
		}
		return any;
	}

	/** The lowest pillar on this spot from which a cell due comes into reach. */
	private void pillarAt(ServerPlayer player, Node node, Search s) {
		BlockPos foot = node.at();
		if (solidPlan.contains(foot) || unreachable.contains(foot)) return;
		if (s.active.stream().noneMatch(work -> Math.abs(work.at.getX() - foot.getX()) <= 4 && Math.abs(work.at.getZ() - foot.getZ()) <= 4)) return;
		for (int height = 1; height <= MAX_PILLAR; height++) {
			BlockPos head = foot.above(height + 1);
			// The sky over a pillar is often not looked at yet; the climb looks before it jumps.
			if (known(player, head) != null && !open(player, head) || solidPlan.contains(foot.above(height - 1))) return;
			if (triedSpots.contains(foot.above(height))) continue;
			double score = reached(player, foot.above(height), eyeAt(player, foot.above(height)), s) / (6.0D + node.walked() + 2.0D * height);
			if (score > s.bestScore) { s.bestScore = score; s.best = foot; s.bestHeight = height; }
		}
	}

	/** The lowest pillar here from which the body steps onto a wall or roof with work in reach. */
	private void roofAt(ServerPlayer player, Node node, Search s) {
		BlockPos foot = node.at();
		if (solidPlan.contains(foot) || unreachable.contains(foot)) return;
		for (int height = 1; height <= MAX_PILLAR; height++) {
			BlockPos top = foot.above(height), head = top.above();
			if (known(player, head) != null && !open(player, head) || solidPlan.contains(foot.above(height - 1))) return;
			// Not up through a hole that has to be closed: the way down would keep it open.
			if (triedSpots.contains(top) || solidPlan.contains(top) || solidPlan.contains(head)) continue;
			for (Direction way : Direction.Plane.HORIZONTAL) for (BlockPos on : List.of(top.relative(way), top.relative(way).above())) {
				if (s.seen.contains(on) || !standable(player, on)) continue;
				Double found = s.roofs.get(on);
				if (found == null) found = roof(player, on, s);
				double score = found / (6.0D + node.walked() + 2.0D * height);
				if (score > s.bestScore) { s.bestScore = score; s.best = foot; s.bestHeight = height; }
			}
		}
	}

	/** The most cells any spot of the roof that {@code start} belongs to reaches; every spot of it remembers the answer. */
	private double roof(ServerPlayer player, BlockPos start, Search s) {
		ArrayDeque<BlockPos> open = new ArrayDeque<>(List.of(start));
		Set<BlockPos> roof = new HashSet<>(open);
		double best = 0.0D;
		while (!open.isEmpty() && roof.size() < ROOF_NODES) {
			BlockPos at = open.poll();
			if (best < 8.0D && !triedSpots.contains(at)) best = Math.max(best, reached(player, at, eyeAt(player, at), s));
			for (Direction way : Direction.Plane.HORIZONTAL) {
				BlockPos under = at.relative(way).below();
				if (best == 0.0D) for (Work work : s.active) if (work.at.equals(under) && work.kind != null && !leaned.contains(under) && !digs(player, work) && leans(player, at, way, work, s)) best = 1.0D;
				BlockPos to = step(player, at, way);
				if (to != null && to.getY() >= start.getY() - 1 && !s.seen.contains(to) && inBounds(player, to) && roof.add(to)) open.add(to);
			}
		}
		for (BlockPos at : roof) s.roofs.put(at, best);
		return best;
	}

	/** Back to the top of a pillar it left standing, to dig it away from there. */
	private boolean climbDown(ServerPlayer player, Search s, long now) {
		for (Tower tower : towers) {
			if (!s.seen.contains(tower.top())) continue;
			// One block of it is dug from beside; so is one in a hole to be filled, where the way down ends in the hole.
			if (tower.top().getY() - tower.foot().getY() == 1 || left.stream().anyMatch(work -> work.kind != null && work.at.equals(tower.top()))) continue;
			goingDown = tower;
			walkTo(player, tower.top(), now);
			return true;
		}
		return false;
	}

	/** The pillar is dug away from beside it. */
	private void takeAway(Tower tower) {
		for (BlockPos at = tower.foot(); at.getY() < tower.top().getY(); at = at.above()) {
			Work work = new Work(at, null);
			work.trim = work.own = true;
			left.add(work);
		}
	}

	private TickResult walkTo(ServerPlayer player, BlockPos spot, long now) {
		legs.clear();
		trail = Map.of();
		doorsOnTrail.clear();
		if (search != null) for (Node node : search.spots) {
			if (!node.at().equals(spot)) continue;
			trail = trail(node);
			trail.forEach((at, state) -> { if (state.getBlock() instanceof net.minecraft.world.level.block.DoorBlock) doorsOnTrail.add(at); });
			boolean straight = node.walked() <= 3.0D + 1.5D * Math.sqrt(spot.distSqr(player.blockPosition()));
			int n = 0;
			// Walking forgets in seconds what it does not see, a builder knows the wall it laid: up there it goes step by step, each one in sight from the last.
			boolean blind = spot.getY() > player.blockPosition().getY() && SeenTerrain.remembered(player, spot.getX(), spot.getY() - 1, spot.getZ()) == null;
			// Down a ledge it goes landing by landing: a walk that heads for the far end runs on over the next edge too.
			Node after = node;
			for (Node at = node.from(); at != null && at.from() != null; after = at, at = at.from()) {
				boolean ledge = at.at().getY() - after.at().getY() >= 2 || at.from().at().getY() - at.at().getY() >= 2;
				boolean rise = blind && at.at().getY() != at.from().at().getY();
				if ((++n % 3 == 0 && !straight || ledge || rise) && !hangs(player, at.at())) legs.addFirst(at.at());
			}
			break;
		}
		search = null;
		phase = Phase.WORK;
		walkTo = spot;
		barren++;
		if (origin != null) LOGGER.info("[plan] {} walks from {} to {}: {} cells left, {} set aside, {} of {} stand", name(player), xyz(player.blockPosition()), xyz(spot), left.size(), failed.size(), standing, total);
		nextLeg(now);
		return running();
	}

	/** What it last saw of the cells along this way, the drops in it and one to each side. */
	private Map<BlockPos, BlockState> trail(Node end) {
		Map<BlockPos, BlockState> out = new HashMap<>();
		for (Node node = end; node != null; node = node.from()) {
			int from = node.from() == null ? node.at().getY() : node.from().at().getY(), low = Math.min(from, node.at().getY()) - 1, high = Math.max(from, node.at().getY()) + 2;
			for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) for (int y = low; y <= high; y++) {
				BlockPos at = new BlockPos(node.at().getX() + x, y, node.at().getZ() + z);
				BlockState state = note == null ? null : note.laidUnseen.get(at.asLong());
				if (state == null) state = lastSeen.get(at.asLong());
				if (state == null && note != null) state = note.saw.get(at.asLong());
				if (state != null) out.put(at, state);
			}
		}
		return out;
	}

	/** A door on the way opens and shuts while the body walks: the way keeps it as last seen, and one half seen tells the other. */
	private void seeDoors(ServerPlayer player) {
		var open = net.minecraft.world.level.block.DoorBlock.OPEN;
		var terrain = SeenTerrain.of(player);
		for (BlockPos at : doorsOnTrail) {
			if (!terrain.eyeSeesNow(at.getX(), at.getY(), at.getZ())) continue;
			BlockState state = known(player, at);
			if (state == null) continue;
			trail.put(at, state);
			if (!(state.getBlock() instanceof net.minecraft.world.level.block.DoorBlock)) continue;
			boolean lower = state.getValue(net.minecraft.world.level.block.DoorBlock.HALF) == net.minecraft.world.level.block.state.properties.DoubleBlockHalf.LOWER;
			BlockPos other = lower ? at.above() : at.below();
			BlockState half = trail.get(other);
			if (half == null || half.getBlock() != state.getBlock() || half.getValue(open).equals(state.getValue(open)) || terrain.eyeSeesNow(other.getX(), other.getY(), other.getZ())) continue;
			half = half.setValue(open, state.getValue(open));
			trail.put(other, half);
			lastSeen.put(other.asLong(), half);
			// Looking for a place, before there is one, it has laid nothing yet.
			if (note != null) note.laidUnseen.remove(other.asLong());
		}
	}

	private void nextLeg(long now) {
		BlockPos to = legs.isEmpty() ? walkTo : legs.poll();
		lastLeg = to;
		walk = new ServerNavigationController(Vec3.atBottomCenterOf(to), to == walkTo ? 0.35D : 0.6D, false, now, 20_000L).withWalkedGround(trail);
	}

	private TickResult climb(ServerPlayer player, Search s, long now) {
		if (!s.best.equals(player.blockPosition())) {
			BlockPos spot = s.best;
			int height = s.bestHeight;
			walkTo(player, spot, now);
			// The same search runs again from there and finds this pillar first.
			LOGGER.info("[plan] {} walks to {} to step up {}", name(player), xyz(spot), height);
			return running();
		}
		// Tall grass in the way of the look down keeps the hand off the ground under it.
		for (BlockPos plant : List.of(s.best.above(), s.best)) {
			BlockState state = known(player, plant);
			if (state == null || state.isAir() || !state.getFluidState().isEmpty() || !clearedPlants.add(plant)) continue;
			try {
				child = hands.clear(player, plant, Math.min(DIG_TIMEOUT_MS, Math.max(1L, deadline - now)));
				childFor = null;
				search = null;
				phase = Phase.WORK;
				return running();
			} catch (AgentDomainException refused) {
				child = null;
			}
		}
		String item = stepBlock(player, s.bestHeight, null);
		if (item == null) {
			for (Work work : new ArrayList<>(s.active)) { work.why = "too high to reach: needs " + s.bestHeight + " dirt or cobblestone to step up on"; drop(work); }
			search = null;
			phase = Phase.WORK;
			return running();
		}
		pillarFoot = s.best;
		pillarTop = pillarFoot.getY() + s.bestHeight;
		triedSpots.add(pillarFoot.above(s.bestHeight));
		barren++;
		childFor = null;
		child = new ServerBuildController(ServerBuildController.Structure.PILLAR, null, item, s.bestHeight, Math.min(60_000L, Math.max(1L, deadline - now)), now, hands.building());
		LOGGER.info("[plan] {} steps up {} at {} on {}", name(player), s.bestHeight, xyz(pillarFoot), item);
		search = null;
		phase = Phase.WORK;
		return running();
	}

	/** A plain carried block for the pillar, one the plan does not need where there is one. */
	private String stepBlock(ServerPlayer player, int height, Map<String, Integer> asked) {
		Map<String, Integer> need = asked == null ? new HashMap<>() : asked;
		if (asked == null) for (Work work : left) if (work.kind != null && !work.prop) need.merge(work.kind.item(), 1, Integer::sum);
		String best = null;
		int bestSpare = Integer.MIN_VALUE;
		for (int slot = 0; slot < 36; slot++) {
			ItemStack stack = player.getInventory().getItem(slot);
			if (!(stack.getItem() instanceof BlockItem) || !ServerBuildController.pillarFiller(stack)) continue;
			String item = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
			int have = ServerBuildController.carried(player, item), spare = have - need.getOrDefault(item, 0);
			if (have >= height && spare > bestSpare && (asked == null || spare >= height)) { best = item; bestSpare = spare; }
		}
		return best;
	}

	/** Digs the pillar away under the feet, block by block, back to the ground. */
	private TickResult descend(ServerPlayer player, long now) {
		if (!player.onGround()) return running();
		BlockPos feet = player.blockPosition();
		boolean off = feet.getX() != pillarFoot.getX() || feet.getZ() != pillarFoot.getZ();
		if (off || feet.getY() <= pillarFoot.getY() || descendTries > 6) {
			// Slipped off or stuck on it: what is left of it is dug away like anything else.
			if (off || feet.getY() > pillarFoot.getY()) takeAway(new Tower(pillarFoot, pillarFoot.atY(Math.max(pillarTop, off ? pillarTop : feet.getY()))));
			pillarFoot = null;
			descendTries = 0;
			newSpot();
			phase = Phase.WORK;
			return running();
		}
		descendTries++;
		// Off the middle, a foot stays on what stands beside the pillar.
		if (EdgeLean.offMiddle(player, feet) && middled != feet.getY()) {
			middled = feet.getY();
			childFor = null;
			child = EdgeLean.middle(feet.immutable());
			return running();
		}
		try {
			childFor = null;
			child = hands.clear(player, feet.below(), Math.min(DIG_TIMEOUT_MS, Math.max(1L, deadline - now)));
		} catch (AgentDomainException refused) {
			child = null;
			ServerLookController.turnToward(player, Vec3.atCenterOf(feet.below()));
			pause = 3;
		}
		return running();
	}

	private TickResult childTick(ServerPlayer player, long now) {
		TickResult result = child.tick(player, now);
		if (result.state() == State.RUNNING) return running();
		child.cancel(player);
		child = null;
		if (childFor == null) {
			if (phase == Phase.DESCEND) { if (result.state() == State.SUCCEEDED) descendTries = 0; return running(); }
			newSpot();
			if (result.state() != State.SUCCEEDED) {
				LOGGER.info("[plan] {} {} stopped: {} {}", name(player), pillarFoot != null ? "pillar" : "step", result.reasonCode(), result.message());
				if (pillarFoot != null) phase = Phase.DESCEND;
			}
			return running();
		}
		Work work = childFor;
		childFor = null;
		currentTicks = 0;
		if (leaning) {
			leaning = false;
			newSpot();
			if (result.state() != State.SUCCEEDED) { work.why = result.reasonCode() + " " + result.message(); trace(player, "lean failed: " + work.why); return running(); }
			finished(work, true);
			laidAs = player.level().getBlockState(work.at);
			left.remove(work);
			return running();
		}
		click = null;
		if (result.state() != State.SUCCEEDED && current == work) return giveUpHere(player, work, result.reasonCode() + " " + result.message());
		opened++;
		trace(player, "cleared " + xyz(work.at));
		// The next block waits for its turn: the rest in the way comes out first.
		if (work.kind != null && (work.at.getY() > origin.getY() || buried.contains(work.at.below()))) current = null;
		return running();
	}

	/** The spot one step {@code way} from {@code from}: level, one up with room to jump, or up to three down; null when none is known. */
	private BlockPos step(ServerPlayer player, BlockPos from, Direction way) {
		BlockPos level = from.relative(way);
		if (standable(player, level)) return level;
		if (standable(player, level.above()) && open(player, from.above(2))) return level.above();
		// Over a ladder, to go down it.
		if (climbable(player, level.below()) && open(player, level) && open(player, level.above())) return level;
		if (!open(player, level) || !open(player, level.above())) return null;
		for (int down = 1; down <= 3; down++) {
			BlockPos at = level.below(down);
			if (standable(player, at)) return at;
			if (!open(player, at)) return null;
		}
		return null;
	}

	/** Footing under this cell, or in it: a carpet, thin snow or a lower slab. */
	private boolean standable(ServerPlayer player, BlockPos at) {
		BlockState in = known(player, at), below = known(player, at.below());
		if (in == null) return false;
		// Leaves of a tree wither away under the feet once its trunk is cut.
		if (below != null && below.is(BlockTags.LEAVES) && !drawn.contains(at.below())) return false;
		double sill = top(player, at, in);
		if (sill > 0.0D && sill <= 0.5D) {
			if (!in.getFluidState().isEmpty() || TravelBuilder.fire(in) || !open(player, at.above()) || sill > 0.2D && !open(player, at.above(2))) return false;
		} else {
			if (below == null || !below.getFluidState().isEmpty() || TravelBuilder.fire(below)
					|| !(below.isFaceSturdy(player.level(), at.below(), Direction.UP) || top(player, at.below(), below) >= 0.875D && top(player, at.below(), below) <= 1.0D || below.getBlock() instanceof net.minecraft.world.level.block.StairBlock)) return false;
			if (!open(player, at) || !open(player, at.above())) return false;
		}
		for (Direction side : Direction.Plane.HORIZONTAL) if (TravelBuilder.lava(known(player, at.relative(side)))) return false;
		return true;
	}

	/** The height of a block that fills its cell from side to side; 0 for none or a narrower one. */
	private static double top(ServerPlayer player, BlockPos at, BlockState state) {
		var shape = state.getCollisionShape(player.level(), at);
		if (shape.isEmpty()) return 0.0D;
		AABB box = shape.bounds();
		return box.minX <= 0.07D && box.minZ <= 0.07D && box.maxX >= 0.93D && box.maxZ >= 0.93D && shape.toAabbs().size() == 1 ? box.maxY : 0.0D;
	}

	/** Known, with room for the body and nothing that hurts; a door or gate the hand opens is no wall. */
	private boolean open(ServerPlayer player, BlockPos at) {
		if (at.equals(shut)) return false;
		BlockState state = known(player, at);
		return state != null && (state.getCollisionShape(player.level(), at).isEmpty() || state.is(BlockTags.WOODEN_DOORS) || state.is(BlockTags.CLIMBABLE))
				&& state.getFluidState().isEmpty() && !TravelBuilder.fire(state);
	}

	private boolean climbable(ServerPlayer player, BlockPos at) {
		BlockState state = known(player, at);
		return state != null && state.is(BlockTags.CLIMBABLE);
	}

	/** On a ladder with nothing underfoot, or in a doorway: a way through, no place to work from. */
	private boolean hangs(ServerPlayer player, BlockPos at) {
		BlockState state = known(player, at);
		return state != null && (state.is(BlockTags.CLIMBABLE) || state.is(BlockTags.WOODEN_DOORS)) || climbable(player, at.below());
	}

	private boolean inBounds(ServerPlayer player, BlockPos at) {
		if (origin == null) return Math.max(Math.abs(at.getX() - player.getBlockX()), Math.abs(at.getZ() - player.getBlockZ())) <= 2 * SCOUT_APART + 4;
		BlockPos low = origin.offset(plan.low), high = origin.offset(plan.high), feet = player.blockPosition();
		return at.getX() >= Math.min(low.getX(), feet.getX()) - 6 && at.getX() <= Math.max(high.getX(), feet.getX()) + 6
				&& at.getZ() >= Math.min(low.getZ(), feet.getZ()) - 6 && at.getZ() <= Math.max(high.getZ(), feet.getZ()) + 6;
	}

	private Vec3 eyeAt(ServerPlayer player, BlockPos spot) {
		BlockState in = known(player, spot);
		double sill = in == null ? 0.0D : top(player, spot, in);
		return Vec3.atBottomCenterOf(spot).add(0.0D, player.getEyeHeight() + (sill <= 0.5D ? sill : 0.0D), 0.0D);
	}

	// Ends

	private TickResult finish(ServerPlayer player) {
		// Something may have gone since it was placed: a torch that fell, a block a mob took.
		if (!rechecked) {
			rechecked = true;
			Set<BlockPos> known = new HashSet<>();
			for (Work work : failed) known.add(work.at);
			for (BuildPlan.Cell cell : plan.cells) {
				Work work = new Work(origin.offset(cell.offset()), cell.kind());
				if (known.contains(work.at) || done(player, work) || cell.kind() == null && known(player, work.at) == null) continue;
				left.add(work);
				if (cell.kind() != null) standing--;
			}
			if (!left.isEmpty()) return running();
		}
		if (failed.isEmpty()) {
			note.finished = true;
			return end(player, TickResult.succeeded("PLAN_BUILT", facts()));
		}
		Map<String, Integer> lacking = new TreeMap<>();
		StringBuilder text = new StringBuilder();
		int named = 0, other = 0;
		for (Work work : failed) {
			if (work.kind != null && work.why.endsWith(" left")) { lacking.merge(work.kind.item(), 1, Integer::sum); continue; }
			other++;
			if (named++ < 6) text.append(named > 1 ? "; " : "").append(work.kind == null ? "to open" : shortName(work.kind.item())).append(" at ").append(xyz(work.at)).append(": ").append(work.why);
		}
		StringBuilder items = new StringBuilder();
		lacking.forEach((item, count) -> items.append(items.isEmpty() ? "" : ", ").append(count).append(" more ").append(shortName(item)));
		if (other == 0) return fail(player, "BUILD_SHORT", "The rest needs " + items + again());
		return fail(player, "BUILD_BLOCKED", other + " cell" + (other == 1 ? " is" : "s are") + " not as drawn: " + text + (other > 6 ? "; and " + (other - 6) + " more" : "")
				+ (items.isEmpty() ? "" : "; also short of " + items) + again());
	}

	private String again() {
		return origin == null || note == null ? "" : "; the same order with at " + xyz(origin) + " goes on from here";
	}

	private String facts() {
		if (note == null) return "build plan";
		int own = stillThere.size() + (pillarFoot != null ? pillarTop - pillarFoot.getY() : 0);
		for (Work work : left) if (work.own) own++;
		for (Tower tower : towers) own += tower.top().getY() - tower.foot().getY();
		long unlooked = fromMemory.stream().filter(at -> !lastSeen.containsKey(at.asLong())).count();
		return "build plan: " + standing + " of " + total + " blocks stand as drawn at " + xyz(origin) + " (the plan's 0,0,0; from " + xyz(origin.offset(plan.low)) + " to "
				+ xyz(origin.offset(plan.high)) + "); placed " + placed + ", cleared " + opened + " cells"
				+ (footed.isEmpty() ? "" : "; put " + footed.size() + " blocks of its own where the ground was missing under a door or carpet")
				+ (falls > 0 ? "; fell " + falls + " times without much harm" : "")
				+ (unlooked > 0 ? "; " + unlooked + " of them are out of sight now and were taken to stand as they were left" : "")
				+ (own > 0 ? "; " + own + " blocks of its own step-up pillar still stand" : "")
				+ (pillarFoot != null && pillarTop > pillarFoot.getY() ? "; it stands on that pillar, " + (pillarTop - pillarFoot.getY()) + " above the ground" : "");
	}

	private double progress() {
		return total == 0 ? 0.0D : Math.min(0.99D, standing / (double) total);
	}

	private TickResult running() { return TickResult.running(progress()); }

	private TickResult danger(ServerPlayer player) {
		float health = player.getHealth();
		if (health < lastHealth - 0.01F) {
			String source = player.getLastDamageSource() == null ? "unknown" : player.getLastDamageSource().getMsgId();
			// A stumble off a step is part of building: noted, and it goes on.
			if (source.equals("fall") && lastHealth - health <= ThreatPerception.BUILD_SMALL_FALL && health >= ThreatPerception.BUILD_FALL_HEALTH) {
				LOGGER.info("[plan] {} fell for {} at {}", name(player), lastHealth - health, xyz(player.blockPosition()));
				lastHealth = health;
				falls++;
				return null;
			}
			return fail(player, "DAMAGE_TAKEN", String.format(Locale.ROOT, "Took %.1f damage (%s); health %.1f", lastHealth - health, source, health) + again());
		}
		lastHealth = health;
		if (player.isInLava()) return fail(player, "IN_LAVA", "The body is in lava");
		if (player.isOnFire()) return fail(player, "ON_FIRE", "The body is burning");
		if (player.tickCount % 5 != 0) return null;
		double range = ThreatPerception.BUILD_MOB_RANGE;
		return player.level().getEntitiesOfClass(Mob.class, player.getBoundingBox().inflate(range), mob -> player.distanceTo(mob) <= range && ThreatPerception.isSensedThreat(player, mob))
				.stream().min(Comparator.comparingDouble(player::distanceTo))
				.map(nearest -> fail(player, "HOSTILE_NEAR", String.format(Locale.ROOT, "%s %s %.1f blocks away", BuiltInRegistries.ENTITY_TYPE.getKey(nearest.getType()),
						nearest.getUUID(), player.distanceTo(nearest)) + again())).orElse(null);
	}

	private TickResult fail(ServerPlayer player, String code, String why) {
		LOGGER.info("[plan] {} {} in {}: {}", name(player), code, phase, why);
		return end(player, TickResult.failed(code, facts() + "; " + why, progress()));
	}

	private TickResult end(ServerPlayer player, TickResult result) {
		cancel(player);
		return result;
	}

	private double distanceTo(ServerPlayer player, BlockPos at) {
		AABB box = AABB.encapsulatingFullBlocks(at.offset(plan.low), at.offset(plan.high));
		return Math.sqrt(box.distanceToSqr(player.position()));
	}

	/** The cell as last seen: sight memory fades in ten seconds, a builder remembers the place it builds on. */
	private BlockState known(ServerPlayer player, BlockPos at) {
		var terrain = SeenTerrain.of(player);
		if (note != null && !note.laidUnseen.isEmpty()) {
			BlockState laidThere = note.laidUnseen.get(at.asLong());
			if (laidThere != null && !terrain.eyeSeesNow(at.getX(), at.getY(), at.getZ())) return laidThere;
			if (laidThere != null) note.laidUnseen.remove(at.asLong());
		}
		BlockState state = terrain.known(at.getX(), at.getY(), at.getZ());
		if (state == null) {
			state = lastSeen.get(at.asLong());
			return state == null && note != null ? note.saw.get(at.asLong()) : state;
		}
		lastSeen.put(at.asLong(), state);
		return state;
	}

	/** Reads the next {@code cells} of the place against the eye, so what comes into view while working is noticed; true at the end of a round. */
	private boolean glance(ServerPlayer player, int cells) {
		BlockPos feet = player.blockPosition(), low, high;
		if (origin == null) {
			int x = SITE_RADIUS + (plan.high.getX() - plan.low.getX() + 2) / 2, z = SITE_RADIUS + (plan.high.getZ() - plan.low.getZ() + 2) / 2;
			low = feet.offset(-x, -6, -z);
			high = feet.offset(x, 6, z);
		} else {
			BlockPos a = origin.offset(plan.low), b = origin.offset(plan.high);
			low = new BlockPos(Math.min(a.getX(), feet.getX()) - 6, Math.min(a.getY(), feet.getY()) - 3, Math.min(a.getZ(), feet.getZ()) - 6);
			high = new BlockPos(Math.max(b.getX(), feet.getX()) + 6, Math.max(b.getY(), feet.getY()) + 2, Math.max(b.getZ(), feet.getZ()) + 6);
		}
		int sizeX = high.getX() - low.getX() + 1, sizeY = high.getY() - low.getY() + 1, sizeZ = high.getZ() - low.getZ() + 1, all = sizeX * sizeY * sizeZ;
		BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
		for (int i = 0; i < cells; i++) {
			if (glanced >= all) { glanced = 0; return true; }
			int n = glanced++;
			known(player, at.set(low.getX() + n % sizeX, low.getY() + n / sizeX % sizeY, low.getZ() + n / sizeX / sizeY));
		}
		return false;
	}

	private static String describe(BlockState state) { return BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath(); }
	private static String shortName(String item) { return item.startsWith("minecraft:") ? item.substring(10) : item; }
	private static String name(ServerPlayer player) { return player.getGameProfile().name(); }
	private static String xyz(BlockPos at) { return at.getX() + "," + at.getY() + "," + at.getZ(); }
}
