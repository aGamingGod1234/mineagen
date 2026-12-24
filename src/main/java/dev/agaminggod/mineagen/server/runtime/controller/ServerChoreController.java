package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.server.perception.ObservationVisibility;
import dev.agaminggod.mineagen.server.perception.ObservedDrops;
import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import dev.agaminggod.mineagen.server.perception.ThreatPerception;
import dev.agaminggod.mineagen.server.runtime.AdvancedInteractionService;
import dev.agaminggod.mineagen.server.runtime.HotbarSwapTarget;
import dev.agaminggod.mineagen.server.runtime.TargetSightline;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

/**
 * What farm's jobs share: one step at a time (look round, walk, break, collect, click), each an ordinary player action,
 * and an end on damage, a sensed hostile or the timeout. Jobs only choose the next step from what the body has seen.
 */
abstract class ServerChoreController implements ServerController {
	static final long BREAK_TIMEOUT_MS = 15_000L;
	private static final long WALK_TIMEOUT_MS = 30_000L;
	/** A held right button clicks once every 4 ticks in vanilla. */
	private static final int CLICK_GAP_TICKS = 4;
	private static final int SCAN_TICKS = 20;
	private static final int LOOK_HEADINGS = 4;
	private static final double DROP_SEARCH = 2.0D;
	/** Other places to look round from when too little was seen: ground hides what stands behind a slope or a trunk. */
	private static final int MOST_LOOKOUTS = 5;
	private static final long LOOKOUT_TIME_MS = 10_000L;

	protected final FarmJobs.Hands hands;
	protected final long startedAt;
	private final long deadline;
	private final BlockPos named;
	protected final int radius;
	/** The middle of the work: the named cell, else where the body stood at the start. */
	protected BlockPos center;

	private float lastHealth = Float.NaN;
	private final Map<UUID, double[]> hostileDistances = new HashMap<>();
	private ServerNavigationController walk;
	private Object walkFor;
	private boolean walkCrouched;
	/** Targets a crouched walk could not get to: it neither opens gates nor steps down. */
	private final Set<Object> upright = new HashSet<>();
	/** A gate or door a walk opened and left open, shut before the next step so no animal gets out. */
	private final LinkedHashSet<BlockPos> gates = new LinkedHashSet<>();
	private List<UUID> collecting = List.of();
	private boolean collectCrouched;
	private final Map<Object, Integer> walks = new HashMap<>(), failedWalks = new HashMap<>();
	private ServerController breaking;
	private BlockPos breakingAt;
	private Set<UUID> itemsBefore = Set.of();
	protected final LinkedHashSet<UUID> drops = new LinkedHashSet<>();
	private KillDropCollector collector;
	private boolean arrived;
	private int heading;
	private float firstYaw;
	private int nextScan, nextClick;
	/** Where the body looked all round so far, and whether every place worth it was tried. */
	private final List<Vec3> looked = new java.util.ArrayList<>();
	private int lookouts;
	private boolean lookedAll;
	/** Whether something was done since the last look round: only a look that finds nothing more ends the job. */
	private boolean worked;
	/** What was left alone, and why; the first reason stays. */
	protected final Map<Object, String> skipped = new LinkedHashMap<>();

	ServerChoreController(BlockPos named, int radius, long timeoutMs, long now, FarmJobs.Hands hands) {
		if (timeoutMs <= 0L) throw new IllegalArgumentException("timeoutMs must be positive");
		this.named = named == null ? null : named.immutable();
		this.radius = radius;
		this.startedAt = now;
		this.deadline = now + timeoutMs;
		this.hands = hands;
	}

	/** Takes in what is seen from this pose. */
	abstract void scan(ServerPlayer player);

	/** Starts or does the next step; null when nothing seen is left to do. */
	abstract TickResult next(ServerPlayer player, long now);

	/** The result once a look round found nothing more. */
	abstract TickResult finish(ServerPlayer player, long now);

	/** What was done so far, for every result's text; empty when nothing was. */
	abstract String facts(ServerPlayer player);

	/** A finished break: its cell is open now. */
	void broke(ServerPlayer player, BlockPos at) {
	}

	abstract double progress();

	/** Whether the order lacks something that may stand just out of sight, so it is worth looking from elsewhere. */
	abstract boolean wantsMore(ServerPlayer player);

	/** Whether {@link #wantsMore} still has a place to look from. */
	protected final boolean canLookOn(ServerPlayer player) {
		return !lookedAll && wantsMore(player);
	}

	/** Whether a sensed hostile near ends this job; damage always does. */
	boolean stopsForMobs(ServerPlayer player) {
		return true;
	}

	/** Whether a gate a walk left open may be shut now; false while something is still to come through it. */
	boolean mayShutGates(ServerPlayer player) {
		return true;
	}

	/** Whether the walk under way ends here; it does not count as a failed one. */
	boolean breaksOffWalk(ServerPlayer player) {
		return false;
	}

	/** The result code when the time runs out. */
	String timeoutCode() {
		return "FARM_TIMEOUT";
	}

	/** Whether this job's ground is spoilt by a landing, so its walks go round gaps instead of jumping them. */
	boolean tender() {
		return false;
	}

	/** Whether a walk from here to there goes over ground a drop or a jump would spoil: it is walked crouched. */
	boolean careful(ServerPlayer player, Vec3 to) {
		return false;
	}

	@Override
	public final TickResult tick(ServerPlayer player, long now) {
		if (!player.isAlive()) return stop(player, "AGENT_DEAD", "Agent player died");
		if (Float.isNaN(lastHealth)) lastHealth = player.getHealth();
		if (now >= deadline) {
			// Said before the cancel, which forgets a tree cut half through.
			String text = withFacts(player, "timeoutMs ran out");
			cancel(player);
			return TickResult.timedOut(timeoutCode(), text, progress());
		}
		TickResult danger = danger(player);
		if (danger != null) return danger;
		if (center == null) {
			center = named == null ? player.blockPosition() : named;
			firstYaw = player.getYRot();
		}
		if (breaking != null) return breakTick(player, now);
		if (collector != null) return collectTick(player, now);
		if (walk != null) {
			TickResult walked = walkTick(player, now);
			if (walked != null) return walked;
		}
		if (!gates.isEmpty() && mayShutGates(player) && shutGate(player, now)) return running();
		if (!arrived) {
			if (named != null && player.position().distanceTo(Vec3.atBottomCenterOf(center)) > Math.max(3.0D, radius / 2.0D)) {
				if (walks.getOrDefault(center, 0) >= 3) return stop(player, "NO_WAY_THERE", "No walkable way to " + cell(center) + " ("
						+ skipped.getOrDefault(center, "no route") + "); travel_to it first");
				return walkTo(player, center, Vec3.atBottomCenterOf(center), Math.max(2.0D, radius / 3.0D), now);
			}
			arrived = true;
		}
		if (player.tickCount >= nextScan) {
			nextScan = player.tickCount + SCAN_TICKS;
			scan(player);
		}
		if (heading < LOOK_HEADINGS) return look(player);
		TickResult step = next(player, now);
		if (step != null) return step;
		if (collectDrops(player, now)) return running();
		if (worked) {
			worked = false;
			heading = 0;
			firstYaw = player.getYRot();
			return running();
		}
		if (canLookOn(player)) {
			Vec3 spot = lookouts < MOST_LOOKOUTS && deadline - now > LOOKOUT_TIME_MS ? lookout(player) : null;
			// The last word is next()'s: it may have kept something for when nothing more is found.
			if (spot == null) {
				lookedAll = true;
				return running();
			}
			heading = 0;
			firstYaw = player.getYRot();
			// A place that turns out not to be reached is not chosen again; past ground no crouched walk crosses the next goes upright.
			looked.add(spot);
			if (upright.contains("lookout " + lookouts)) upright.add("lookout " + (lookouts + 1));
			return walkTo(player, "lookout " + ++lookouts, spot, 1.0D, now);
		}
		if (!gates.isEmpty() && mayShutGates(player) && leaveGateway(player, now)) return running();
		for (BlockPos gate : gates) skip("gate " + cell(gate), "the gate at " + cell(gate) + " still stands open");
		TickResult result = finish(player, now);
		cancel(player);
		return result;
	}

	@Override
	public void cancel(ServerPlayer player) {
		if (walk != null) walk.cancel(player);
		if (breaking != null) breaking.cancel(player);
		if (collector != null) collector.cancel(player);
		walk = null;
		breaking = null;
		collector = null;
	}

	@Override
	public void resumed(ServerPlayer player) {
		lastHealth = Float.NaN;
		if (walk != null) walk.resumed(player);
		if (breaking != null) breaking.resumed(player);
	}

	/** Lets go of a block half broken, without a word against it: after a pause the body may stand elsewhere. */
	protected final void dropBreak(ServerPlayer player) {
		if (breaking != null) breaking.cancel(player);
		breaking = null;
		breakingAt = null;
	}

	/** Turns once all round before the next step: something seen earlier is not where it was. */
	protected final void lookRound(ServerPlayer player) {
		heading = 0;
		firstYaw = player.getYRot();
	}

	/** One slow turn round, looking a little down as over a field, taking in each quarter. */
	private TickResult look(ServerPlayer player) {
		double yaw = Math.toRadians(firstYaw + 90.0D * heading);
		Vec3 eye = player.getEyePosition();
		if (ServerLookController.turnToward(player, eye.add(-Math.sin(yaw) * 6.0D, -2.0D, Math.cos(yaw) * 6.0D))) {
			scan(player);
			if (++heading == LOOK_HEADINGS) looked.add(player.position());
		}
		return running();
	}

	/** The nearest seen ground well away from every place looked from so far, inside the job's own circle; null when none is left. */
	private Vec3 lookout(ServerPlayer player) {
		double apart = Math.max(3.0D, radius * 0.6D), out = Math.max(3.0D, radius * 0.8D);
		List<BlockPos> spots = new java.util.ArrayList<>();
		for (int dx = -radius; dx <= radius; dx += 2) for (int dz = -radius; dz <= radius; dz += 2) {
			if (dx * dx + dz * dz <= out * out) for (int dy = -4; dy <= 6; dy++) spots.add(center.offset(dx, dy, dz));
		}
		BlockPos spot = FarmPlan.lookout(spots, looked, apart, player.position(), feet -> stands(player, feet));
		return spot == null ? null : Vec3.atBottomCenterOf(spot);
	}

	/** Seen firm ground, no field, with open room for the body over it. */
	protected static boolean stands(ServerPlayer player, BlockPos feet) {
		BlockPos under = feet.below();
		// The live block only saves a sight check.
		if (!player.level().hasChunk(feet.getX() >> 4, feet.getZ() >> 4) || !player.level().getBlockState(under).isFaceSturdy(player.level(), under, Direction.UP)) return false;
		BlockState floor = known(player, under);
		return floor != null && floor.isFaceSturdy(player.level(), under, Direction.UP) && !floor.is(net.minecraft.world.level.block.Blocks.FARMLAND)
				&& open(player, feet) && open(player, feet.above());
	}

	protected static boolean open(ServerPlayer player, BlockPos at) {
		BlockState state = known(player, at);
		return state != null && state.getFluidState().isEmpty() && state.getCollisionShape(player.level(), at).isEmpty();
	}

	/** Walks within {@code tolerance} of a point for {@code target}; {@link #walksFor} counts the tries. */
	protected final TickResult walkTo(ServerPlayer player, Object target, Vec3 to, double tolerance, long now) {
		walks.merge(target, 1, Integer::sum);
		walkFor = target;
		// No sprint, and crouched on a field: a jump or a step down lands hard enough to trample farmland.
		walkCrouched = !upright.contains(target) && careful(player, to);
		walk = new ServerNavigationController(to, tolerance, false, now, Math.max(1L, Math.min(WALK_TIMEOUT_MS, deadline - now)), false).crouched(walkCrouched).refusesGapJumps(tender());
		TickResult first = walkTick(player, now);
		return first == null ? running() : first;
	}

	protected final int walksFor(Object target) {
		return walks.getOrDefault(target, 0);
	}

	/** Forgets the walks to a target that was reached and is to be gone to again. */
	protected final void reached(Object target) {
		walks.remove(target);
		failedWalks.remove(target);
	}

	/** One right click on the gate from where it is in reach, else a walk back to it; false when that is done or given up. */
	private boolean shutGate(ServerPlayer player, long now) {
		BlockPos gate = gates.getFirst();
		BlockState state = known(player, gate);
		if (state != null && (!state.hasProperty(BlockStateProperties.OPEN) || !state.getValue(BlockStateProperties.OPEN))) {
			gates.remove(gate);
			return false;
		}
		// Still in the opening: the next walk goes on through it.
		if (player.getBoundingBox().inflate(0.1D).intersects(new AABB(gate))) return false;
		String key = "gate " + cell(gate);
		for (Direction face : Direction.values()) {
			Vec3 aim = TargetSightline.block(player.level(), CollisionContext.of(player), player.getEyePosition(), gate, player.blockInteractionRange(), face);
			if (aim == null) continue;
			if (!readyToClick(player, aim)) return true;
			try {
				hands.useBlock(player, gate, face);
				clicked(player, false);
				gates.remove(gate);
				reached(key);
				return true;
			} catch (AgentDomainException refused) {
				clicked(player, false);
				if (walks.merge(key, 1, Integer::sum) < 3) return true;
			}
			break;
		}
		if (walksFor(key) >= 3) {
			skip(key, "the gate at " + cell(gate) + " still stands open");
			gates.remove(gate);
			return false;
		}
		walkTo(player, key, Vec3.atBottomCenterOf(gate), 2.0D, now);
		return true;
	}

	/** The work ended in an open gateway: steps out of it on the nearer side, so it can be shut. */
	private boolean leaveGateway(ServerPlayer player, long now) {
		BlockPos gate = gates.getFirst();
		BlockState state = known(player, gate);
		String key = "gateway " + cell(gate);
		if (state == null || !state.hasProperty(BlockStateProperties.HORIZONTAL_FACING) || walksFor(key) >= 2) return false;
		Direction through = state.getValue(BlockStateProperties.HORIZONTAL_FACING);
		Vec3 one = Vec3.atBottomCenterOf(gate.relative(through, 2)), other = Vec3.atBottomCenterOf(gate.relative(through, -2));
		boolean nearer = one.distanceToSqr(player.position()) <= other.distanceToSqr(player.position());
		walkTo(player, key, nearer == (walksFor(key) == 0) ? one : other, 0.6D, now);
		return true;
	}

	private TickResult walkTick(ServerPlayer player, long now) {
		if (player.tickCount >= nextScan) {
			nextScan = player.tickCount + SCAN_TICKS;
			scan(player);
		}
		boolean brokenOff = breaksOffWalk(player);
		TickResult result = brokenOff ? null : walk.tick(player, now);
		if (!brokenOff && result.state() == State.RUNNING) return running();
		BlockPos open = walk.doorLeftOpen();
		if (open != null) gates.add(open.immutable());
		walk.cancel(player);
		walk = null;
		if (brokenOff) return null;
		if (result.state() != State.SUCCEEDED && walkCrouched) upright.add(walkFor);
		else if (result.state() != State.SUCCEEDED && failedWalks.merge(walkFor, 1, Integer::sum) >= 2) skip(walkFor, "no way to it (" + result.reasonCode() + ")");
		return null;
	}

	/** Breaks one block by break_block's own gates; a refusal skips it. */
	protected final TickResult startBreak(ServerPlayer player, BlockPos at, long now) {
		itemsBefore = itemsNear(player, at).stream().map(Entity::getUUID).collect(java.util.stream.Collectors.toSet());
		try {
			breaking = hands.breakBlock(player, at, Math.max(1L, Math.min(BREAK_TIMEOUT_MS, deadline - now)));
		} catch (AgentDomainException refused) {
			skip(at, refused.code());
			return running();
		}
		breakingAt = at.immutable();
		return breakTick(player, now);
	}

	private TickResult breakTick(ServerPlayer player, long now) {
		TickResult result = breaking.tick(player, now);
		if (result.state() == State.RUNNING) return running();
		BlockPos at = breakingAt;
		breaking = null;
		breakingAt = null;
		if (result.state() != State.SUCCEEDED) {
			skip(at, result.reasonCode());
			return running();
		}
		worked = true;
		witness(player, at, itemsBefore);
		broke(player, at);
		return running();
	}

	/** Remembers what the body saw fall near a cell, all but {@code before}. */
	protected final void witness(ServerPlayer player, BlockPos at, Set<UUID> before) {
		for (ItemEntity item : itemsNear(player, at)) {
			if (before.contains(item.getUUID()) || !ObservationVisibility.canSeeEntity(player, item)) continue;
			ObservedDrops.remember(player, item, ObservedDrops.Source.BREAK);
			drops.add(item.getUUID());
		}
	}

	protected static List<ItemEntity> itemsNear(ServerPlayer player, BlockPos at) {
		return player.level().getEntitiesOfClass(ItemEntity.class, new AABB(at).inflate(DROP_SEARCH),
				item -> item.isAlive() && !item.getItem().isEmpty());
	}

	/** Starts picking up the drops still lying there; false when there are none. */
	protected final boolean collectDrops(ServerPlayer player, long now) {
		drops.removeIf(id -> !(player.level().getEntity(id) instanceof ItemEntity item) || !item.isAlive());
		if (drops.isEmpty() || deadline - now < 1_000L) return false;
		collect(player, List.copyOf(drops), careful(player, player.position()), now);
		drops.clear();
		return true;
	}

	private void collect(ServerPlayer player, List<UUID> items, boolean crouched, long now) {
		collecting = items;
		collectCrouched = crouched;
		collector = new KillDropCollector(items, hands::mayTake, now, Math.min(60_000L, Math.min(5_000L + 1_500L * items.size(), deadline - now - 500L)))
				.refusingLavaGaps().refusingGaps(tender()).crouched(crouched);
	}

	private TickResult collectTick(ServerPlayer player, long now) {
		String summary = collector.tick(player, now);
		if (summary == null) return running();
		collector.cancel(player);
		gates.addAll(collector.doorsLeftOpen());
		collector = null;
		// Crouched it takes no step down: what lies lower is fetched upright.
		List<UUID> left = collecting.stream().filter(id -> player.level().getEntity(id) instanceof ItemEntity item && item.isAlive()).toList();
		if (collectCrouched && !left.isEmpty() && deadline - now >= 1_000L) {
			collect(player, left, false, now);
			return running();
		}
		for (String part : summary.split("; ")) if (part.startsWith("left ") && left.stream().anyMatch(id -> part.contains(id.toString()))) skip("drop " + part, part);
		return running();
	}

	/** Holds the first carried stack that fits; false when none is carried. */
	protected static boolean hold(ServerPlayer player, Predicate<ItemStack> wanted) {
		Inventory inventory = player.getInventory();
		if (wanted.test(player.getMainHandItem())) return true;
		int slot = slotOf(player, wanted);
		if (slot < 0) return false;
		if (slot >= 9) {
			if (player.containerMenu != player.inventoryMenu) player.closeContainer();
			int hotbar = HotbarSwapTarget.spare(inventory);
			if (AdvancedInteractionService.swapIntoHotbar(player, slot, hotbar) != null) return false;
			slot = hotbar;
		}
		inventory.setSelectedSlot(slot);
		return wanted.test(player.getMainHandItem());
	}

	protected static int slotOf(ServerPlayer player, Predicate<ItemStack> wanted) {
		for (int slot = 0; slot < 36; slot++) {
			ItemStack stack = player.getInventory().getItem(slot);
			if (!stack.isEmpty() && wanted.test(stack)) return slot;
		}
		return -1;
	}

	protected static int carried(ServerPlayer player, Predicate<ItemStack> wanted) {
		int count = 0;
		for (int slot = 0; slot < 36; slot++) {
			ItemStack stack = player.getInventory().getItem(slot);
			if (!stack.isEmpty() && wanted.test(stack)) count += stack.getCount();
		}
		return count;
	}

	protected static Predicate<ItemStack> item(String id) {
		return stack -> !stack.isEmpty() && id.equals(itemId(stack));
	}

	protected static String itemId(ItemStack stack) {
		return BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
	}

	protected static boolean within(ServerPlayer player, BlockPos at) {
		return VeinPlan.reachable(player.getEyePosition(), at, player.blockInteractionRange());
	}

	/** Null once {@code aimAt} is in reach and sight, and for a break (no face) looked at; three walks, each nearer, before it is left alone. */
	protected final TickResult comeCloser(ServerPlayer player, BlockPos standBy, BlockPos aimAt, Direction face, long now) {
		Vec3 aim = within(player, aimAt) ? sight(player, aimAt, face) : null;
		if (aim != null) return face != null || ServerLookController.turnToward(player, aim) ? null : running();
		int tries = walksFor(aimAt);
		if (tries >= 3) {
			skip(aimAt, "not in reach and sight from beside it");
			return running();
		}
		return walkTo(player, aimAt, Vec3.atBottomCenterOf(standBy), tries == 0 ? 2.5D : tries == 1 ? 1.5D : 1.0D, now);
	}

	protected static Vec3 sight(ServerPlayer player, BlockPos at, Direction face) {
		return TargetSightline.block(player.level(), CollisionContext.of(player), player.getEyePosition(), at, player.blockInteractionRange(), face);
	}

	/** One right click; the refusal's words, or null. */
	protected final String click(ServerPlayer player, BlockPos at, Direction face) {
		try {
			hands.useBlock(player, at, face);
			clicked(player, true);
			return null;
		} catch (AgentDomainException refused) {
			clicked(player, false);
			return refused.code();
		}
	}

	/** Turns to the point; true on the tick the view rests on it and the button may be pressed again. */
	protected final boolean readyToClick(ServerPlayer player, Vec3 point) {
		return ServerLookController.turnToward(player, point) && player.tickCount >= nextClick;
	}

	/** Every click, accepted or not, waits out the button's own gap. */
	protected final void clicked(ServerPlayer player, boolean changed) {
		nextClick = player.tickCount + CLICK_GAP_TICKS;
		worked |= changed;
	}

	private TickResult danger(ServerPlayer player) {
		float health = player.getHealth();
		if (health < lastHealth - 0.01F) {
			String source = player.getLastDamageSource() == null ? "unknown" : player.getLastDamageSource().getMsgId();
			return stop(player, "DAMAGE_TAKEN", String.format(Locale.ROOT, "Took %.1f damage (%s); health %.1f", lastHealth - health, source, health));
		}
		lastHealth = health;
		if (player.tickCount % 5 != 0 || !stopsForMobs(player)) return null;
		Mob nearest = null;
		double range = ThreatPerception.VEIN_MOB_RANGE;
		for (Mob mob : player.level().getEntitiesOfClass(Mob.class, player.getBoundingBox().inflate(range),
				mob -> player.distanceTo(mob) <= range && ThreatPerception.isSensedThreat(player, mob)
						&& ServerDigController.stopsDig(player, mob, hostileDistances, true))) {
			if (nearest == null || player.distanceTo(mob) < player.distanceTo(nearest)) nearest = mob;
		}
		return nearest == null ? null : stop(player, "HOSTILE_NEAR", String.format(Locale.ROOT, "%s %s at %s, %.1f blocks away",
				BuiltInRegistries.ENTITY_TYPE.getKey(nearest.getType()), nearest.getUUID(), cell(nearest.blockPosition()), player.distanceTo(nearest)));
	}

	protected final TickResult stop(ServerPlayer player, String code, String why) {
		String text = withFacts(player, why);
		cancel(player);
		return TickResult.failed(code, text, progress());
	}

	private String withFacts(ServerPlayer player, String why) {
		String facts = facts(player);
		return facts.isEmpty() ? why : why + "; so far " + facts;
	}

	protected final TickResult running() {
		return TickResult.running(Math.max(0.0D, Math.min(1.0D, progress())));
	}

	protected final void skip(Object target, String why) {
		skipped.putIfAbsent(target instanceof BlockPos at ? at.immutable() : target, why);
	}

	/** "; left alone: ..." for up to four skipped things, or empty. */
	protected final String leftAlone() {
		if (skipped.isEmpty()) return "";
		List<String> rows = skipped.entrySet().stream().limit(4)
				.map(row -> row.getKey() instanceof BlockPos at ? cell(at) + " (" + row.getValue() + ")" : row.getValue()).toList();
		return "; left alone: " + String.join(", ", rows) + (skipped.size() > rows.size() ? " and " + (skipped.size() - rows.size()) + " more" : "");
	}

	protected final long remaining(long now) {
		return Math.max(1L, deadline - now);
	}

	protected final double seconds(long now) {
		return (now - startedAt) / 1000.0D;
	}

	protected static BlockState known(ServerPlayer player, BlockPos at) {
		return SeenTerrain.of(player).known(at.getX(), at.getY(), at.getZ());
	}

	protected static String blockId(BlockState state) {
		return BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
	}

	protected static String cell(BlockPos at) {
		return at.getX() + "," + at.getY() + "," + at.getZ();
	}
}
