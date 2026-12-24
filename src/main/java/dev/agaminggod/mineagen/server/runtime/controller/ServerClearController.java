package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import dev.agaminggod.mineagen.server.perception.ThreatPerception;
import dev.agaminggod.mineagen.server.runtime.TargetSightline;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

/**
 * clear_box: "dig a hole here", "tear that wall down", "flatten this". Takes away every block in a box, highest first, the
 * way a player does by hand: from where it can stand and see, up a pillar of its own where the arm is too short, never the
 * block it stands on unless it has seen where it lands. At the end it takes its pillar away and climbs out of the hole. It
 * goes only by blocks the body has seen; those it left standing are reported with the reason.
 */
public final class ServerClearController implements ServerController {
	/** What the controller needs from the action executor. */
	public interface Hands {
		/** The ordinary walk to a place further off that places and digs nothing; it finds the height itself. */
		ServerController walk(double x, double z, double tolerance, long timeoutMs);

		/** One break with the best tool carried, through the ordinary gates; throws an AgentDomainException when refused. */
		ServerController dig(ServerPlayer body, BlockPos at, long timeoutMs);

		/** Steps up {@code height} blocks on {@code item}. */
		ServerController pillar(ServerPlayer body, String item, int height, long timeoutMs);
	}

	public static final int MAX_SIDE = 32;
	public static final int MAX_CELLS = 4096;
	/** Further than this from the box, the AI walks there first. */
	static final double MAX_START_DISTANCE = 64.0D;
	/** Nearer than this the body sees the box well enough to begin. */
	static final double ARRIVE = 5.0D;
	/** Rows worked at a time, from the highest that still stands. */
	static final int ROWS = 3;
	static final int MAX_PILLAR = 12;
	/** A drop of this many blocks hurts nobody. */
	static final int SAFE_DROP = 3;
	static final int ROUND_BOX = 6;
	static final long DIG_MS = 30_000L;
	static final long WALK_MS = 20_000L;
	static final long PILLAR_MS = 60_000L;
	static final int NODES = 1500;
	static final long LOOK_NANOS = 1_500_000L;
	static final long GLANCE_NANOS = 400_000L;
	static final long SEARCH_NANOS = 1_500_000L;
	static final int LOOK_ROUNDS = 3;
	/** Decisions in a row that dug nothing before what is left of the highest rows is given up. */
	static final int MAX_IDLE = 24;
	/** A pillar from which nothing was dug counts as this many. */
	static final int PILLAR_IDLE = 6;
	static final float SMALL_FALL = 3.0F;
	private static final String NO_SPOT = "no place to stand where the arm reaches";

	private enum Phase { APPROACH, LOOK, WORK, SEARCH, LEAVE }

	private record Node(BlockPos at, Node from) { }

	/** One look for a place to work from, spread over ticks. */
	private static final class Search {
		final ArrayDeque<Node> open = new ArrayDeque<>();
		final Set<BlockPos> met = new HashSet<>();
		final List<Node> spots = new ArrayList<>();
		final List<BlockPos> cells;
		int next;
		int climb;

		Search(List<BlockPos> cells) { this.cells = cells; }
	}

	private final BlockPos low;
	private final BlockPos high;
	private final Set<String> only;
	private final long timeoutMs;
	private final long deadline;
	private final Hands hands;
	private final CombatInputLease input = new CombatInputLease();

	/** Blocks as this body last saw them, its own changes included: sight memory fades in seconds, a digger's does not. */
	private final Long2ObjectOpenHashMap<BlockState> saw = new Long2ObjectOpenHashMap<>();
	/** Cells changed by its own hand and not looked at since. */
	private final LongOpenHashSet mine = new LongOpenHashSet();
	/** Its own pillars. */
	private final Set<BlockPos> own = new HashSet<>();
	private final Map<BlockPos, String> kept = new HashMap<>();
	private final Map<BlockPos, Integer> tries = new HashMap<>();
	/** Places it stood on, or did not get to, since the last block came away. */
	private final Set<BlockPos> badSpots = new HashSet<>();
	/** Places it has already stepped up from. */
	private final Set<BlockPos> climbed = new HashSet<>();

	private Phase phase = Phase.APPROACH;
	private ResourceKey<Level> dimension;
	private float lastHealth;
	private int look;
	private int lookTicks;
	private int lookRounds;
	private int glanced;
	private boolean secondTry;
	private boolean cleaning;
	private boolean leaving;
	private boolean gone;
	/** Off a height the far side goes first; false once nothing on the far side is in reach. */
	private boolean farFirst = true;
	private int idle;
	private int dug;
	private String need;
	private String stuckIn;

	private Search search;
	private ServerController child;
	private BlockPos digging;
	private BlockPos pillarFoot;
	private int pillarHeight;
	private ServerController walk;
	private BlockPos walkTo;
	private int middleTicks;

	public ServerClearController(BlockPos a, BlockPos b, Set<String> only, long timeoutMs, long now, Hands hands) {
		low = new BlockPos(Math.min(a.getX(), b.getX()), Math.min(a.getY(), b.getY()), Math.min(a.getZ(), b.getZ()));
		high = new BlockPos(Math.max(a.getX(), b.getX()), Math.max(a.getY(), b.getY()), Math.max(a.getZ(), b.getZ()));
		this.only = Set.copyOf(only);
		int x = high.getX() - low.getX() + 1, y = high.getY() - low.getY() + 1, z = high.getZ() - low.getZ() + 1;
		if (x > MAX_SIDE || y > MAX_SIDE || z > MAX_SIDE || (long) x * y * z > MAX_CELLS) {
			throw new AgentDomainException("CLEAR_TOO_BIG", "The box is " + x + "x" + y + "x" + z + "; at most " + MAX_SIDE + " a side and "
					+ MAX_CELLS + " blocks in one order: clear it in parts, the highest first");
		}
		if (timeoutMs <= 0L) throw new IllegalArgumentException("timeoutMs must be positive");
		this.timeoutMs = timeoutMs;
		this.deadline = now + timeoutMs;
		this.hands = Objects.requireNonNull(hands, "hands must not be null");
	}

	@Override
	public TickResult tick(ServerPlayer player, long now) {
		if (!player.isAlive()) return fail(player, "AGENT_DEAD", "the body died");
		if (dimension == null) { dimension = player.level().dimension(); lastHealth = player.getHealth(); }
		if (!player.level().dimension().equals(dimension)) return fail(player, "ACTION_DIMENSION_CHANGED", "the body changed dimension");
		if (now >= deadline) {
			return end(player, TickResult.timedOut("CLEAR_TIMED_OUT", facts(true) + "; the " + timeoutMs / 1000L + " s ran out" + again(), progress()));
		}
		TickResult danger = danger(player);
		if (danger != null) return danger;
		if (phase != Phase.APPROACH && phase != Phase.LOOK) glance(player, System.nanoTime() + GLANCE_NANOS);
		if (child != null) return childTick(player, now);
		if (walk != null) return walkTick(player, now);
		return switch (phase) {
			case APPROACH -> approach(player, now);
			case LOOK -> lookRound(player);
			case WORK -> work(player, now);
			case SEARCH -> searchTick(player, now);
			case LEAVE -> leave(player, now);
		};
	}

	@Override
	public void cancel(ServerPlayer player) {
		if (child != null) child.cancel(player);
		child = null;
		if (walk != null) walk.cancel(player);
		walk = null;
		input.release();
	}

	@Override
	public void resumed(ServerPlayer player) {
		if (child != null) child.resumed(player);
		if (walk != null) walk.resumed(player);
	}

	// Getting there and looking

	private TickResult approach(ServerPlayer player, long now) {
		double away = Math.sqrt(AABB.encapsulatingFullBlocks(low, high).distanceToSqr(player.position()));
		if (away > MAX_START_DISTANCE) {
			return fail(player, "CLEAR_TOO_FAR", String.format(Locale.ROOT, "the box is %.0f blocks away; travel_to within %.0f blocks of it first", away, MAX_START_DISTANCE));
		}
		double x = Math.clamp(player.getX(), low.getX(), high.getX() + 1.0D), z = Math.clamp(player.getZ(), low.getZ(), high.getZ() + 1.0D);
		if (walkTo != null || Math.hypot(x - player.getX(), z - player.getZ()) <= ARRIVE) {
			walkTo = null;
			phase = Phase.LOOK;
			return running();
		}
		walkTo = BlockPos.containing(x, low.getY(), z);
		walk = hands.walk(x, z, ARRIVE - 2.0D, Math.max(1L, deadline - now));
		return running();
	}

	/** Eight ways round, level and down, and up as well where the box stands higher than the head. */
	private TickResult lookRound(ServerPlayer player) {
		float[] pitches = high.getY() > player.getBlockY() + 2 ? new float[] { 20.0F, 55.0F, -35.0F } : new float[] { 25.0F, 60.0F };
		if (look >= 8 * pitches.length) {
			look = 0;
			lookRounds++;
			phase = Phase.WORK;
			return running();
		}
		if (lookTicks >= 0) {
			double yaw = Math.toRadians(look % 8 * 45.0D), pitch = Math.toRadians(pitches[look / 8]);
			Vec3 point = player.getEyePosition().add(-Math.sin(yaw) * Math.cos(pitch) * 8.0D, -Math.sin(pitch) * 8.0D, Math.cos(yaw) * Math.cos(pitch) * 8.0D);
			if (!ServerLookController.turnToward(player, point) && ++lookTicks < 16) return running();
			lookTicks = -1;
			glanced = 0;
		}
		if (glance(player, System.nanoTime() + LOOK_NANOS)) {
			look++;
			lookTicks = 0;
		}
		return running();
	}

	/** Reads the box and the ground round it and round the feet against the eye until {@code until}; true at the end of a round. */
	private boolean glance(ServerPlayer player, long until) {
		BlockPos feet = player.blockPosition();
		BlockPos from = low.offset(-3, -SAFE_DROP - 1, -3), to = high.offset(3, 3, 3);
		int sizeX = to.getX() - from.getX() + 1, sizeY = to.getY() - from.getY() + 1, sizeZ = to.getZ() - from.getZ() + 1;
		int box = sizeX * sizeY * sizeZ, near = 13 * 9 * 13;
		var terrain = SeenTerrain.of(player);
		while (glanced < box + near) {
			for (int i = 0; i < 16 && glanced < box + near; i++, glanced++) {
				if (glanced < box) refresh(terrain, from.getX() + glanced % sizeX, from.getY() + glanced / sizeX % sizeY, from.getZ() + glanced / sizeX / sizeY);
				else {
					int n = glanced - box;
					refresh(terrain, feet.getX() - 6 + n % 13, feet.getY() - 4 + n / 13 % 9, feet.getZ() - 6 + n / 13 / 9);
				}
			}
			if (System.nanoTime() >= until) break;
		}
		if (glanced < box + near) return false;
		glanced = 0;
		return true;
	}

	private void refresh(SeenTerrain.Reader<BlockState> terrain, int x, int y, int z) {
		long key = BlockPos.asLong(x, y, z);
		if (mine.contains(key)) {
			if (!terrain.eyeSeesNow(x, y, z)) return;
			mine.remove(key);
		}
		BlockState state = terrain.known(x, y, z);
		if (state != null) saw.put(key, state);
	}

	private void refreshRound(ServerPlayer player, BlockPos at) {
		var terrain = SeenTerrain.of(player);
		for (BlockPos cell : BlockPos.betweenClosed(at.offset(-1, -2, -1), at.offset(1, 2, 1))) refresh(terrain, cell.getX(), cell.getY(), cell.getZ());
	}

	private BlockState known(BlockPos at) {
		return saw.get(at.asLong());
	}

	// The work

	private TickResult work(ServerPlayer player, long now) {
		if (!player.onGround() && !player.isInWater()) return running();
		refreshRound(player, player.blockPosition());
		List<BlockPos> cells = cells(player);
		if (cells.isEmpty()) return nothingLeft(player);
		if (idle > MAX_IDLE) {
			for (BlockPos at : cells) giveUp(at, NO_SPOT);
			idle = 0;
			return running();
		}
		Vec3 eye = player.getEyePosition();
		BlockPos footing = player.getOnPos();
		BlockPos next = cells.stream().filter(at -> !at.equals(footing) && sees(player, eye, at))
				.min(Comparator.<BlockPos>comparingInt(at -> -at.getY()).thenComparingDouble(at -> Vec3.atCenterOf(at).distanceToSqr(eye))).orElse(null);
		if (next != null) return dig(player, next, now);
		search = new Search(cells);
		search.open.add(new Node(player.blockPosition().immutable(), null));
		search.met.add(player.blockPosition().immutable());
		phase = Phase.SEARCH;
		return running();
	}

	/** What is to go now: the highest rows that still stand, off a height the far side first so the way back stays. */
	private List<BlockPos> cells(ServerPlayer player) {
		if (cleaning) return own.stream().filter(at -> !kept.containsKey(at) && solid(known(at))).toList();
		List<BlockPos> out = new ArrayList<>();
		int top = Integer.MIN_VALUE;
		for (int y = high.getY(); y >= low.getY() && (top == Integer.MIN_VALUE || y > top - ROWS); y--) {
			for (int x = low.getX(); x <= high.getX(); x++) for (int z = low.getZ(); z <= high.getZ(); z++) {
				BlockPos at = new BlockPos(x, y, z);
				if (!wanted(player, at)) continue;
				out.add(at);
				top = Math.max(top, y);
			}
		}
		BlockPos stair = own.stream().max(Comparator.comparingInt(BlockPos::getY)).orElse(null);
		if (!farFirst || stair == null || out.isEmpty() || player.getBlockY() < stair.getY()) return out;
		double far = out.stream().mapToDouble(at -> flat(at, stair)).max().orElse(0.0D), body = flat(player.blockPosition(), stair);
		return out.stream().filter(at -> flat(at, stair) >= Math.max(far - ROWS, body - 0.1D)).toList();
	}

	private static double flat(BlockPos a, BlockPos b) {
		return Math.hypot(a.getX() - b.getX(), a.getZ() - b.getZ());
	}

	/** Seen to be there and to be taken away; what stays is noted with its reason. */
	private boolean wanted(ServerPlayer player, BlockPos at) {
		BlockState state = known(at);
		if (!solid(state) || own.contains(at) || kept.containsKey(at)) return false;
		String id = id(state);
		if (!only.isEmpty() && !only.contains(id)) return false;
		String why = null;
		if (state.getDestroySpeed(player.level(), at) < 0.0F) why = shortName(id) + ", which cannot be broken";
		else if (state.hasBlockEntity()) why = shortName(id) + ", which may hold things: break_block takes it";
		else if (!only.contains(id) && !(state.getBlock() instanceof DoorBlock || state.getBlock() instanceof FenceGateBlock || state.getBlock() instanceof TrapDoorBlock)
				&& TravelBuilder.unmineable(state) != null) why = shortName(id) + " (left alone: name it in only to break it)";
		else if (state.requiresCorrectToolForDrops() && !player.isCreative() && !toolFor(player, state)) why = shortName(id) + ", which needs a better tool than you carry";
		else {
			for (Direction side : Direction.values()) {
				BlockState beside = side == Direction.DOWN ? null : known(at.relative(side));
				if (beside == null || beside.getFluidState().isEmpty()) continue;
				why = "beside " + (TravelBuilder.lava(beside) ? "lava" : "water") + ", which would pour in";
				break;
			}
		}
		if (why == null) return true;
		kept.put(at, why);
		return false;
	}

	/** A block to dig; air, fire and open water are not. */
	private static boolean solid(BlockState state) {
		return state != null && !state.isAir() && !(state.getBlock() instanceof net.minecraft.world.level.block.LiquidBlock) && !TravelBuilder.fire(state);
	}

	private static boolean toolFor(ServerPlayer player, BlockState state) {
		for (int slot = 0; slot < 36; slot++) if (player.getInventory().getItem(slot).isCorrectToolForDrops(state)) return true;
		return false;
	}

	private static boolean sees(ServerPlayer player, Vec3 eye, BlockPos at) {
		double reach = player.blockInteractionRange() - 0.3D;
		if (new AABB(at).distanceToSqr(eye) > reach * reach) return false;
		return TargetSightline.block(player.level(), CollisionContext.of(player), eye, at, reach, null) != null;
	}

	private TickResult dig(ServerPlayer player, BlockPos at, long now) {
		if (tries.merge(at, 1, Integer::sum) > 4) {
			giveUp(at, "it did not come away");
			return running();
		}
		try {
			child = hands.dig(player, at, Math.clamp(deadline - now, 1L, DIG_MS));
			digging = at;
		} catch (AgentDomainException refused) {
			child = null;
			if ("TARGET_NOT_VISIBLE".equals(refused.code())) ServerLookController.turnToward(player, Vec3.atCenterOf(at));
			else if ("TARGET_AIR".equals(refused.code())) put(at, player.level().getBlockState(at));
			else giveUp(at, "LAVA_BEHIND".equals(refused.code()) ? "lava behind it" : "PROTECTION_DENIED".equals(refused.code()) ? "protected" : refused.getMessage());
		}
		return running();
	}

	private TickResult childTick(ServerPlayer player, long now) {
		TickResult result = child.tick(player, now);
		if (result.state() == State.RUNNING) return running();
		child.cancel(player);
		child = null;
		if (digging == null) return onPillar(player, result);
		BlockPos at = digging;
		digging = null;
		if (result.state() != State.SUCCEEDED) {
			if (tries.getOrDefault(at, 0) >= 2) giveUp(at, result.message());
			return running();
		}
		// A plant in front may have gone first: the cell is read, not assumed.
		put(at, player.level().getBlockState(at));
		if (!solid(known(at))) {
			tries.remove(at);
			badSpots.clear();
			if (!own.remove(at)) {
				dug++;
				climbed.clear();
				idle = 0;
			}
		}
		refreshRound(player, at);
		for (Direction side : Direction.values()) {
			if (!TravelBuilder.lava(known(at.relative(side)))) continue;
			return fail(player, "LAVA_OPENED", "lava showed at " + xyz(at.relative(side)) + " behind the block it dug: step back and seal it, then give the order again");
		}
		return running();
	}

	/** Its own hand changed this cell. */
	private void put(BlockPos at, BlockState state) {
		saw.put(at.asLong(), state);
		mine.add(at.asLong());
	}

	private void giveUp(BlockPos at, String why) {
		kept.put(at.immutable(), why);
	}

	/** Everything it knows of is gone or set aside: looks again, goes back once for what was out of reach, then clears up and leaves. */
	private TickResult nothingLeft(ServerPlayer player) {
		if (!cleaning && !leaving) {
			boolean unseen = unseen() > 0, missed = kept.containsValue(NO_SPOT);
			if (lookRounds < LOOK_ROUNDS && dug > 0 && (missed && !secondTry || unseen)) {
				if (missed) { secondTry = true; kept.values().removeIf(NO_SPOT::equals); }
				badSpots.clear();
				phase = Phase.LOOK;
				return running();
			}
			cleaning = true;
			return running();
		}
		if (!leaving && inHole(player)) {
			leaving = true;
			idle = 0;
			climbed.clear();
			phase = Phase.LEAVE;
			return running();
		}
		int seen = unseen();
		boolean whole = kept.isEmpty() && seen == 0;
		if (whole || dug > 0) return end(player, whole ? TickResult.succeeded("CLEARED", facts(false)) : TickResult.succeeded("CLEAR_PARTLY", facts(true)));
		return fail(player, "CLEAR_NOTHING_DONE", "nothing in the box could be taken away");
	}

	private int unseen() {
		int count = 0;
		for (BlockPos at : BlockPos.betweenClosed(low, high)) if (known(at) == null) count++;
		return count;
	}

	// Places to work from

	private TickResult searchTick(ServerPlayer player, long now) {
		long until = System.nanoTime() + SEARCH_NANOS;
		Search s = search;
		if (!spread(player, s, until)) return running();
		for (; s.next < s.spots.size(); s.next++) {
			if (System.nanoTime() >= until) return running();
			BlockPos spot = s.spots.get(s.next).at();
			if (badSpots.contains(spot) || spot.equals(player.blockPosition()) || leaving && inBoxAcross(spot)) continue;
			Vec3 eye = eyeAt(player, spot);
			BlockPos under = spot.below();
			if (s.cells.stream().anyMatch(at -> !at.equals(under) && sees(player, eye, at))) return walk(player, spot, now);
		}
		if (farFirst && !own.isEmpty() && !cleaning) {
			farFirst = false;
			search = null;
			phase = Phase.WORK;
			return running();
		}
		// Nowhere else: down through the block underfoot, if it is to go and the landing is seen.
		BlockPos under = player.getOnPos();
		boolean itsOwn = own.contains(under);
		if ((itsOwn || s.cells.contains(under)) && landing(under)) {
			TickResult middled = middle(player, under);
			if (middled != null) return middled;
			search = null;
			phase = Phase.WORK;
			return dig(player, under, now);
		}
		if (!cleaning) {
			for (; s.climb < s.spots.size(); s.climb++) {
				if (System.nanoTime() >= until) return running();
				BlockPos spot = s.spots.get(s.climb).at();
				int height = climbed.contains(spot) ? 0 : climbFor(player, spot, s.cells);
				if (height <= 0) continue;
				String item = filler(player, height);
				if (item == null) {
					need = height + " spare dirt or cobblestone to climb on";
					break;
				}
				if (!spot.equals(player.blockPosition())) return walk(player, spot, now);
				return pillar(player, spot, item, height, now);
			}
		}
		search = null;
		phase = Phase.WORK;
		for (BlockPos at : s.cells) giveUp(at, NO_SPOT);
		return running();
	}

	/** Finds the places it can walk to over seen ground; true once it has them all. */
	private boolean spread(ServerPlayer player, Search s, long until) {
		while (!s.open.isEmpty()) {
			if (System.nanoTime() >= until) return false;
			Node node = s.open.poll();
			s.spots.add(node);
			if (s.spots.size() >= NODES) { s.open.clear(); break; }
			for (Direction way : Direction.Plane.HORIZONTAL) {
				BlockPos to = step(player, node.at(), way);
				if (to != null && near(player, to) && s.met.add(to)) s.open.add(new Node(to, node));
			}
		}
		return true;
	}

	private boolean near(ServerPlayer player, BlockPos at) {
		BlockPos feet = player.blockPosition();
		return at.getX() >= Math.min(low.getX(), feet.getX()) - ROUND_BOX && at.getX() <= Math.max(high.getX(), feet.getX()) + ROUND_BOX
				&& at.getZ() >= Math.min(low.getZ(), feet.getZ()) - ROUND_BOX && at.getZ() <= Math.max(high.getZ(), feet.getZ()) + ROUND_BOX;
	}

	/** One step: level, one up with room to jump, or a drop that hurts nobody. */
	private BlockPos step(ServerPlayer player, BlockPos from, Direction way) {
		BlockPos level = from.relative(way);
		if (standable(player, level)) return level;
		if (standable(player, level.above()) && open(player, from.above(2))) return level.above();
		if (!open(player, level) || !open(player, level.above())) return null;
		for (int down = 1; down <= SAFE_DROP; down++) {
			BlockPos at = level.below(down);
			if (standable(player, at)) return at;
			if (!open(player, at)) return null;
		}
		return null;
	}

	private boolean standable(ServerPlayer player, BlockPos at) {
		BlockPos under = at.below();
		BlockState below = known(under);
		if (below == null || !below.getFluidState().isEmpty() || TravelBuilder.fire(below) || below.is(BlockTags.LEAVES)
				|| !below.isFaceSturdy(player.level(), under, Direction.UP) || !open(player, at) || !open(player, at.above())) return false;
		for (Direction side : Direction.Plane.HORIZONTAL) if (TravelBuilder.lava(known(at.relative(side)))) return false;
		return true;
	}

	/** Seen, with room for the body and nothing that hurts or wets. */
	private boolean open(ServerPlayer player, BlockPos at) {
		BlockState state = known(at);
		return state != null && state.getCollisionShape(player.level(), at).isEmpty() && state.getFluidState().isEmpty() && !TravelBuilder.fire(state);
	}

	private static Vec3 eyeAt(ServerPlayer player, BlockPos spot) {
		return Vec3.atBottomCenterOf(spot).add(0.0D, player.getEyeHeight(), 0.0D);
	}

	/** Whether the body has seen ground at most {@link #SAFE_DROP} under the block it would drop through, and no lava on the way there or beside it. */
	private boolean landing(BlockPos under) {
		for (int down = 1; down <= SAFE_DROP; down++) {
			BlockState state = known(under.below(down));
			if (state == null || TravelBuilder.lava(state) || TravelBuilder.fire(state)) return false;
			for (Direction side : Direction.Plane.HORIZONTAL) if (TravelBuilder.lava(known(under.below(down - 1).relative(side)))) return false;
			if (state.isSolid()) return true;
		}
		return false;
	}

	/** To the middle of the block first: off it, a foot stays on what stands beside. Null once there. */
	private TickResult middle(ServerPlayer player, BlockPos under) {
		double dx = under.getX() + 0.5D - player.getX(), dz = under.getZ() + 0.5D - player.getZ();
		if (Math.max(Math.abs(dx), Math.abs(dz)) <= 0.15D || ++middleTicks > 40) {
			middleTicks = 0;
			input.release();
			return null;
		}
		input.apply(player, new AgentInputState(1.0F, 0.0F, false, true, false, false, false, (float) Math.toDegrees(Math.atan2(-dx, dz)), 60.0F,
				player.getInventory().getSelectedSlot(), InteractionHand.MAIN_HAND));
		return running();
	}

	private TickResult walk(ServerPlayer player, BlockPos spot, long now) {
		Map<BlockPos, BlockState> trail = new HashMap<>();
		if (search != null) for (Node node = search.spots.stream().filter(one -> one.at().equals(spot)).findFirst().orElse(null); node != null; node = node.from()) {
			for (BlockPos at : BlockPos.betweenClosed(node.at().offset(-1, -1 - SAFE_DROP, -1), node.at().offset(1, 2, 1))) {
				BlockState state = known(at);
				if (state != null) trail.put(at.immutable(), state);
			}
		}
		walkTo = spot;
		walk = new ServerNavigationController(Vec3.atBottomCenterOf(spot), 0.35D, false, now, Math.clamp(deadline - now, 1L, WALK_MS)).withWalkedGround(trail);
		search = null;
		if (phase == Phase.SEARCH) phase = Phase.WORK;
		idle++;
		return running();
	}

	private TickResult walkTick(ServerPlayer player, long now) {
		TickResult result = walk.tick(player, now);
		if (result.state() == State.RUNNING) return running();
		walk.cancel(player);
		walk = null;
		if (phase == Phase.APPROACH) {
			if (result.state() == State.SUCCEEDED) return running();
			return fail(player, result.reasonCode(), "on the way to the box: " + result.message());
		}
		// Got there and still sees nothing to dig, or did not get there: not again until something has changed.
		badSpots.add(walkTo);
		if (result.state() != State.SUCCEEDED) climbed.add(walkTo);
		return running();
	}

	// Its own pillar

	/** How high it must stand at {@code spot} to reach one of the cells; 0 when no height does. */
	private int climbFor(ServerPlayer player, BlockPos spot, List<BlockPos> cells) {
		List<BlockPos> beside = cells.stream().filter(at -> flat(at, spot) <= 3.6D && at.getY() > spot.getY() + 2 && flat(at, spot) > 0.5D)
				.sorted(Comparator.comparingDouble(at -> at.distSqr(spot))).limit(12).toList();
		if (beside.isEmpty()) return 0;
		for (int height = 1; height <= MAX_PILLAR; height++) {
			BlockState over = known(spot.above(height + 1));
			if (over != null && !open(player, spot.above(height + 1))) return 0;
			Vec3 eye = eyeAt(player, spot.above(height));
			for (BlockPos at : beside) if (sees(player, eye, at)) return Math.min(MAX_PILLAR, roomFor(player, spot, height, at));
		}
		return 0;
	}

	/** Level with the block to go where the column is free that high, so the top of what stands there is in sight too. */
	private int roomFor(ServerPlayer player, BlockPos spot, int height, BlockPos at) {
		int best = height;
		for (int up = height + 1; up <= at.getY() + 1 - spot.getY(); up++) {
			BlockState over = known(spot.above(up + 1));
			if (over != null && !open(player, spot.above(up + 1))) break;
			best = up;
		}
		return best;
	}

	/** A plain carried block of which there are enough, the commonest one. */
	private static String filler(ServerPlayer player, int height) {
		String best = null;
		int most = height - 1;
		for (int slot = 0; slot < 36; slot++) {
			ItemStack stack = player.getInventory().getItem(slot);
			if (!ServerBuildController.pillarFiller(stack)) continue;
			String item = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
			int have = ServerBuildController.carried(player, item);
			if (have > most) { most = have; best = item; }
		}
		return best;
	}

	private TickResult pillar(ServerPlayer player, BlockPos spot, String item, int height, long now) {
		pillarFoot = spot;
		pillarHeight = height;
		climbed.add(spot);
		farFirst = true;
		idle += PILLAR_IDLE;
		child = hands.pillar(player, item, height, Math.clamp(deadline - now, 1L, PILLAR_MS));
		digging = null;
		search = null;
		if (phase == Phase.SEARCH) phase = Phase.WORK;
		return running();
	}

	private TickResult onPillar(ServerPlayer player, TickResult result) {
		// It laid these itself: read from the world, whether or not the eye is on them.
		for (int up = 0; up < pillarHeight; up++) {
			BlockPos at = pillarFoot.above(up);
			BlockState state = player.level().getBlockState(at);
			put(at, state);
			if (solid(state)) own.add(at);
		}
		if (result.state() != State.SUCCEEDED && result.reasonCode().equals("BUILD_SHORT")) need = pillarHeight + " spare dirt or cobblestone to climb on";
		return running();
	}

	// Out of the hole

	private boolean inBoxAcross(BlockPos at) {
		return at.getX() >= low.getX() && at.getX() <= high.getX() && at.getZ() >= low.getZ() && at.getZ() <= high.getZ();
	}

	private boolean inHole(ServerPlayer player) {
		return dug > 0 && inBoxAcross(player.blockPosition()) && player.getBlockY() <= high.getY();
	}

	/** Walks out where a way leads up; else steps up beside the rim, and takes its pillar away from above as far as the arm goes. */
	private TickResult leave(ServerPlayer player, long now) {
		if (!player.onGround() && !player.isInWater()) return running();
		if (!inBoxAcross(player.blockPosition()) || gone) {
			phase = Phase.WORK;
			leaveRest(player);
			return running();
		}
		if (search == null) {
			search = new Search(List.of());
			search.open.add(new Node(player.blockPosition().immutable(), null));
			search.met.add(player.blockPosition().immutable());
		}
		if (!spread(player, search, System.nanoTime() + SEARCH_NANOS)) return running();
		for (Node node : search.spots) {
			if (inBoxAcross(node.at()) || badSpots.contains(node.at()) || idle > MAX_IDLE) continue;
			return walk(player, node.at(), now);
		}
		int best = MAX_PILLAR + 1;
		BlockPos spot = null;
		for (Node node : search.spots) {
			if (!inBoxAcross(node.at()) || climbed.contains(node.at())) continue;
			for (Direction way : Direction.Plane.HORIZONTAL) {
				if (inBoxAcross(node.at().relative(way))) continue;
				for (int height = 1; height < best; height++) {
					if (!standable(player, node.at().relative(way).above(height))) continue;
					best = height;
					spot = node.at();
				}
			}
		}
		String item = spot == null ? null : filler(player, best);
		if (item == null || idle > MAX_IDLE) {
			stuckIn = spot == null ? "you stand in the hole and no way out was seen" : "you stand in the hole: " + best + " dirt or cobblestone lift you out";
			gone = true;
			search = null;
			return running();
		}
		if (!spot.equals(player.blockPosition())) return walk(player, spot, now);
		return pillar(player, spot, item, best, now);
	}

	/** From the rim, only what of its own pillar the arm reaches: nobody climbs back in for the rest. */
	private void leaveRest(ServerPlayer player) {
		gone = true;
		search = null;
		badSpots.clear();
		Vec3 eye = player.getEyePosition();
		int bottom = own.stream().filter(at -> new AABB(at).distanceToSqr(eye) <= 16.0D).mapToInt(BlockPos::getY).min().orElse(Integer.MAX_VALUE);
		for (BlockPos at : own) if (at.getY() < bottom || stuckIn != null) giveUp(at, "the pillar you climbed out on");
	}

	// Ends

	private TickResult danger(ServerPlayer player) {
		float health = player.getHealth(), lost = lastHealth - health;
		lastHealth = health;
		if (lost > 0.01F) {
			String source = player.getLastDamageSource() == null ? "unknown" : player.getLastDamageSource().getMsgId();
			// A stumble down a step is part of the work.
			if (!source.equals("fall") || lost > SMALL_FALL || health < ThreatPerception.DIG_LOW_HEALTH) {
				return fail(player, "DAMAGE_TAKEN", String.format(Locale.ROOT, "took %.1f damage (%s), health %.1f", lost, source, health) + again());
			}
		}
		if (player.isInLava()) return fail(player, "IN_LAVA", "the body is in lava");
		if (player.isOnFire()) return fail(player, "ON_FIRE", "the body is burning");
		if (player.tickCount % 5 != 0) return null;
		double range = ThreatPerception.BUILD_MOB_RANGE;
		Mob nearest = player.level().getEntitiesOfClass(Mob.class, player.getBoundingBox().inflate(range),
						mob -> player.distanceTo(mob) <= range && ThreatPerception.isSensedThreat(player, mob))
				.stream().min(Comparator.comparingDouble(player::distanceTo)).orElse(null);
		return nearest == null ? null : fail(player, "HOSTILE_NEAR", String.format(Locale.ROOT, "%s %s %.1f blocks away",
				BuiltInRegistries.ENTITY_TYPE.getKey(nearest.getType()), nearest.getUUID(), player.distanceTo(nearest)) + again());
	}

	private TickResult fail(ServerPlayer player, String code, String why) {
		return end(player, TickResult.failed(code, facts(true) + "; " + why, progress()));
	}

	private TickResult end(ServerPlayer player, TickResult result) {
		cancel(player);
		return result;
	}

	private static String again() {
		return "; the same order goes on where it stopped";
	}

	private String facts(boolean rest) {
		StringBuilder out = new StringBuilder("Took away ").append(dug).append(" blocks of the box ").append(xyz(low)).append(" to ").append(xyz(high));
		if (rest) {
			int standing = 0;
			for (BlockPos at : BlockPos.betweenClosed(low, high)) {
				BlockState state = known(at);
				if (solid(state) && !kept.containsKey(at) && !own.contains(at) && (only.isEmpty() || only.contains(id(state)))) standing++;
			}
			if (standing > 0) out.append("; ").append(standing).append(" still to go");
			int unseen = unseen();
			if (unseen > 0) out.append("; ").append(unseen).append(" cells never seen");
		}
		Map<String, Integer> reasons = new TreeMap<>();
		kept.forEach((at, why) -> { if (!own.contains(at)) reasons.merge(why, 1, Integer::sum); });
		reasons.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed()).limit(4)
				.forEach(entry -> out.append("; ").append(entry.getValue()).append(" left: ").append(entry.getKey()));
		if (need != null && reasons.containsKey(NO_SPOT)) out.append("; needs ").append(need);
		if (stuckIn != null) out.append("; ").append(stuckIn);
		if (!own.isEmpty()) {
			BlockPos one = own.stream().max(Comparator.comparingInt(BlockPos::getY)).orElseThrow();
			out.append("; ").append(own.size()).append(" blocks of your own pillar still stand at ").append(xyz(one));
		}
		return out.toString();
	}

	private double progress() {
		long cells = (long) (high.getX() - low.getX() + 1) * (high.getY() - low.getY() + 1) * (high.getZ() - low.getZ() + 1);
		return Math.min(0.99D, dug / (double) cells);
	}

	private TickResult running() {
		return TickResult.running(progress());
	}

	private static String id(BlockState state) {
		return BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
	}

	private static String shortName(String id) {
		return id.startsWith("minecraft:") ? id.substring(10) : id;
	}

	private static String xyz(BlockPos at) {
		return at.getX() + "," + at.getY() + "," + at.getZ();
	}
}
