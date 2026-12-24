package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.runtime.ElapsedTimeAccumulator;
import dev.agaminggod.mineagen.server.runtime.ActionResultFacts;
import dev.agaminggod.mineagen.server.runtime.InventoryRoom;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.AABB;

/** Walks a fake player into a dropped entity and trusts only vanilla collision pickup. */
public final class ServerItemPickupController implements ServerController {
	private static final long DEFAULT_TIMEOUT_MS = 30_000L;
	private static final double REPLAN_DISTANCE_SQUARED = 1.0D;
	/** How far down a drop last seen in the air is followed to the seen ground below it. */
	private static final int SETTLE_BLOCKS = 8;
	/** Just under half an item's width, so a drop that only touches a wall does not count as over it. */
	private static final double DROP_HALF_WIDTH = 0.124D;

	private final ItemEntity item;
	private final ItemStack identity;
	private final int initialInventoryCount;
	private final int initialReceipt;
	private final long timeoutMs;
	/** The walk's own limit ({@link PickupBudget}) within timeoutMs, raised once by the first planned route if longer. */
	private long walkLimitMs;
	private boolean routeKnown;
	/** The first planned route's length and estimated walking time when it raised walkLimitMs, else NaN. */
	private double limitRouteBlocks = Double.NaN, limitRouteSeconds = Double.NaN;
	private final double startDistance;
	/** Replans the walks of this pickup have used; a walk planned again for a moved drop gets only what is left. */
	private int replansSpent;
	private final ElapsedTimeAccumulator elapsedTime;
	private final ResourceKey<Level> startingDimension;
	private ServerNavigationController navigation;
	private Vec3 navigationTarget;
	private final boolean keepLevel;
	private RodPickupStep step;
	/** pickup.rodStep: off never leaves the deck level for a landed rod. */
	static boolean ROD_STEP = dev.agaminggod.mineagen.server.Switches.get("pickup.rodStep");
	private boolean crouched;
	private final double startingY;
	/** pick_up_item's own walks keep the knockback margin and share these holds; null on a fight's or barter's pickup. */
	private KnockbackHolds knockbackHolds;
	private java.util.function.Predicate<ServerPlayer> mayDrop;
	private java.util.Set<String> keep = java.util.Set.of();
	private int roomStacks = KillDropCollector.ROOM_STACKS;
	private final java.util.List<String> thrownForRoom = new java.util.ArrayList<>();
	/** The drop-collecting pickup (mine_vein, {@link KillDropCollector}) refuses to jump a gap floored by lava for a drop. */
	private boolean refuseLavaGapJumps;

	public ServerItemPickupController(ServerPlayer player, ItemEntity item, long startedAt) {
		this(player, item, startedAt, DEFAULT_TIMEOUT_MS);
	}

	public ServerItemPickupController(ServerPlayer player, ItemEntity item, long startedAt, long timeoutMs) {
		Objects.requireNonNull(player, "player must not be null");
		this.item = Objects.requireNonNull(item, "item must not be null");
		if (timeoutMs <= 0L) throw new IllegalArgumentException("timeout must be positive");
		this.identity = item.getItem().copy();
		this.startingY = player.getY();
		if (dev.agaminggod.mineagen.server.perception.ObservationVisibility.canSeeEntity(player, item)) dev.agaminggod.mineagen.server.perception.ObservedDrops.remember(player, item);
		this.keepLevel = item.getItem().is(net.minecraft.world.item.Items.BLAZE_ROD);
		this.initialInventoryCount = countMatching(player, identity);
		this.initialReceipt = dev.agaminggod.mineagen.server.perception.PickupReceipts.collected(player, item.getUUID());
		this.timeoutMs = timeoutMs;
		this.startDistance = player.position().distanceTo(item.position());
		this.walkLimitMs = PickupBudget.walkLimitMs(startDistance, timeoutMs);
		this.elapsedTime = new ElapsedTimeAccumulator(startedAt);
		this.startingDimension = player.level().dimension();
	}

	public ServerItemPickupController keepsKnockbackMargin() {
		this.knockbackHolds = new KnockbackHolds();
		return this;
	}

	/** A full bag throws junk at the drop instead of leaving it; {@code mayDrop} is the protection policy's rule. */
	public ServerItemPickupController makingRoom(java.util.function.Predicate<ServerPlayer> mayDrop, java.util.Set<String> keep) {
		this.mayDrop = mayDrop;
		this.keep = keep;
		return this;
	}

	/** At most this many stacks may still go: one of several pickups that share {@link KillDropCollector#ROOM_STACKS}. */
	ServerItemPickupController roomStacks(int stacks) {
		this.roomStacks = stacks;
		return this;
	}

	/** The stacks this pickup threw away for its drop. */
	java.util.List<String> thrownForRoom() {
		return java.util.List.copyOf(thrownForRoom);
	}

	public ServerItemPickupController crouched(boolean crouched) {
		this.crouched = crouched;
		return this;
	}

	public ServerItemPickupController refusesLavaGapJumps() {
		this.refuseLavaGapJumps = true;
		return this;
	}

	@Override
	public TickResult tick(ServerPlayer player, long nowEpochMs) {
		if (!remainsInDimension(startingDimension, player.level().dimension())) {
			return fail(player, "ACTION_DIMENSION_CHANGED",
					"Agent player changed dimension during item pickup");
		}
		if (!remainsInDimension(startingDimension, item.level().dimension())) {
			return fail(player, "ITEM_UNAVAILABLE", "The dropped item left its starting dimension");
		}
		long elapsedMs = elapsedTime.advance(nowEpochMs);
		int currentCount = countMatching(player, identity);
		boolean alive = item.isAlive() && !item.isRemoved() && !item.getItem().isEmpty();
		ItemPickupProgress.Decision decision = ItemPickupProgress.evaluate(initialInventoryCount, currentCount, initialReceipt,
				dev.agaminggod.mineagen.server.perception.PickupReceipts.collected(player, item.getUUID()), alive,
				elapsedMs - PickupBudget.heldCreditMs(knockbackHolds == null ? 0L : knockbackHolds.heldMs(), walkLimitMs, timeoutMs) >= walkLimitMs);
		return switch (decision) {
			case SUCCEEDED -> succeed(player);
			case ITEM_UNAVAILABLE -> fail(player, "ITEM_UNAVAILABLE", ActionResultFacts.unavailableDrop(player, lastSeenPosition(player), identity));
			case TIMED_OUT -> fail(player, "ITEM_PICKUP_TIMED_OUT", walkLimitMs >= timeoutMs
					? "The player could not physically reach the dropped item"
					: Double.isNaN(limitRouteBlocks)
							? String.format(java.util.Locale.ROOT, "The player could not physically reach the dropped item %.1f blocks away within the %.1f s pickup walk limit",
									startDistance, walkLimitMs / 1000.0D)
							: String.format(java.util.Locale.ROOT,
									"The player could not physically reach the dropped item %.1f blocks away by its %.1f-block planned route%s within the %.1f s pickup walk limit",
									startDistance, limitRouteBlocks, Double.isNaN(limitRouteSeconds) ? ""
											: String.format(java.util.Locale.ROOT, " (about %.1f s to walk over its ground)", limitRouteSeconds),
									walkLimitMs / 1000.0D));
			case RUNNING -> approach(player, nowEpochMs, elapsedMs);
		};
	}

	@Override
	public void cancel(ServerPlayer player) {
		BrinkGuard.keepLevel(player, this, false);
		stopNavigation(player);
	}

	private Vec3 lastSeenPosition(ServerPlayer player) {
		var known = dev.agaminggod.mineagen.server.perception.ObservedDrops.recall(player, item.getUUID());
		return known == null ? null : known.position();
	}

	private TickResult approach(ServerPlayer player, long nowEpochMs, long elapsedMs) {
		Vec3 seenTarget = dev.agaminggod.mineagen.server.perception.ObservedDrops.position(player, item);
		if (seenTarget == null) return fail(player, "ITEM_UNAVAILABLE", "Item is out of view and has no recent witnessed drop position");
		if (!keepLevel && fellOutOfSight(player)) seenTarget = settled(seenTarget, new MinecraftNavigationWorld(player.level(), player));
		// Only an explicit order has its own knockback holds. Fight and barter walks keep their original stance.
		MinecraftNavigationWorld terrain = null;
		if (ROD_STEP && keepLevel && knockbackHolds != null && (step != null || seenTarget.y < startingY - 0.75D && item.onGround())) {
			terrain = new MinecraftNavigationWorld(player.level(), player);
			if (step == null) {
				if (crouched || !player.onGround() || !RodPickupStep.inRange(player.position(), seenTarget)
						|| Math.abs(player.getY() - startingY) > 1.0E-4D) {
					return fail(player, "NO_SEEN_ROUTE", "Only a short, one-block step down to a landed rod is allowed");
				}
				stopNavigation(player);
				step = new RodPickupStep(player.position(), seenTarget, terrain, pickupRegion(player, seenTarget));
			}
			if (!step.stillSafe(player, item, terrain)) {
				return fail(player, "NO_SEEN_ROUTE", "The rod must stay visible and still, with safe footing and no nearby threat");
			}
		}
		// While a witnessed rod falls, approach its column on this deck. Vanilla collision owns collection.
		boolean onDeck = keepLevel && (step == null || step.approaching());
		BrinkGuard.keepLevel(player, this, onDeck, false);
		Vec3 currentTarget = step != null ? step.target()
				: keepLevel ? new Vec3(seenTarget.x, startingY, seenTarget.z) : seenTarget;
		AABB pickupRegion = step != null ? step.pickupRegion() : pickupRegion(player, currentTarget);
		if (player.getBoundingBox().inflate(1.0D, 0.5D, 1.0D).intersects(item.getBoundingBox())) {
			return atDrop(player);
		}
		if (navigation == null || navigationTarget.distanceToSqr(currentTarget) > REPLAN_DISTANCE_SQUARED) {
			navigation = replaceNavigation(
					navigation,
					existing -> {
						replansSpent += existing.stallReplans();
						existing.cancel(player);
					},
					// The walk limit is checked before every step and may grow once a route is planned, so the walk itself runs
					// to the call's timeout.
					() -> {
						ServerNavigationController move = walk(currentTarget, pickupRegion, nowEpochMs, remainingNavigationTimeout(timeoutMs, elapsedMs), replansSpent, crouched,
								onDeck, startingY, knockbackHolds);
						return refuseLavaGapJumps || step != null ? move.refusesLavaGapJumps() : move;
					}
			);
			navigationTarget = currentTarget;
		}
		TickResult result = navigation.tick(player, nowEpochMs);
		if (step != null && result.state() == State.RUNNING && !step.permits(player, terrain, navigation.plannedRoute())) {
			return fail(player, "NO_SEEN_ROUTE", "The rod route needs more than a seen, safe step down");
		}
		if (step != null && step.approaching() && result.state() == State.SUCCEEDED) {
			stopNavigation(player);
			step.reachedLookout();
			return TickResult.running(0.0D);
		}
		if (!routeKnown && !navigation.plannedRoute().isEmpty()) {
			routeKnown = true;
			double routeBlocks = PickupBudget.routeBlocks(player.getX(), player.getY(), player.getZ(), navigation.plannedRoute());
			double routeSeconds = navigation.plannedTravelSeconds();
			long routeLimitMs = PickupBudget.routeLimitMs(walkLimitMs, routeBlocks, routeSeconds, timeoutMs);
			if (routeLimitMs > walkLimitMs) {
				limitRouteBlocks = routeBlocks;
				limitRouteSeconds = routeLimitMs > PickupBudget.walkLimitMs(routeBlocks, timeoutMs) ? routeSeconds : Double.NaN;
			}
			walkLimitMs = routeLimitMs;
		}
		if (awaitingDropLanding(result, item.onGround(), item.isNoGravity(), item.isInWater() || item.isInLava())) {
			// A fresh mining drop has no standing position while airborne: let it fall, then plan from where it lands.
			stopNavigation(player);
			return TickResult.running(0.0D);
		}
		if (result.state() == State.SUCCEEDED) {
			return atDrop(player);
		}
		if (result.state() != State.RUNNING) {
			BrinkGuard.keepLevel(player, this, false);
			stopNavigation(player);
		}
		return result;
	}

	static ServerNavigationController walk(Vec3 target, AABB region, long nowEpochMs, long timeoutMs, int replansSpent, boolean crouched,
			boolean keepLevel, double startingY) {
		return walk(target, region, nowEpochMs, timeoutMs, replansSpent, crouched, keepLevel, startingY, null);
	}

	/** As above; pick_up_item's own walk passes the pickup's {@code knockbackHolds}, every other pickup null. */
	static ServerNavigationController walk(Vec3 target, AABB region, long nowEpochMs, long timeoutMs, int replansSpent, boolean crouched,
			boolean keepLevel, double startingY, KnockbackHolds knockbackHolds) {
		ServerNavigationController move = new ServerNavigationController(target, 0.2D, true, nowEpochMs, timeoutMs, region)
				.stallBudget(PickupBudget.STALL_MS, PickupBudget.replansLeft(replansSpent))
				.seenRouteOnly();
		if (knockbackHolds != null) move.keepsKnockbackMargin(knockbackHolds);
		move.crouched(crouched);
		return keepLevel ? move.onLevel(net.minecraft.util.Mth.floor(startingY + 0.2D)) : move;
	}

	/** In collision range vanilla's pickup owns the inventory; with no slot for the stack the result says so at once. */
	private TickResult atDrop(ServerPlayer player) {
		stopNavigation(player);
		if (!InventoryRoom.canTake(player, item.getItem()) && mayDrop != null && mayDrop.test(player)) {
			ItemStack wanted = item.getItem();
			thrownForRoom.addAll(KillDropCollector.throwJunk(player, wanted, roomStacks - thrownForRoom.size(),
					KillDropCollector.junkBut(net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(wanted.getItem()).toString(), keep), true,
					dev.agaminggod.mineagen.server.runtime.ItemDropLedger.Cause.DIG));
		}
		if (!InventoryRoom.canTake(player, item.getItem())) {
			return fail(player, "INVENTORY_FULL", InventoryRoom.noRoomMessage(item.getItem()));
		}
		return TickResult.running(0.98D);
	}

	private TickResult succeed(ServerPlayer player) {
		BrinkGuard.keepLevel(player, this, false);
		stopNavigation(player);
		return TickResult.succeeded("ITEM_PICKED_UP", "Collected into inventory" + (thrownForRoom.isEmpty() ? "" : "; made room: dropped " + String.join(", ", thrownForRoom)));
	}

	private TickResult fail(ServerPlayer player, String reasonCode, String message) {
		BrinkGuard.keepLevel(player, this, false);
		stopNavigation(player);
		return TickResult.failed(reasonCode, message + (thrownForRoom.isEmpty() ? "" : "; made room: dropped " + String.join(", ", thrownForRoom)), 0.0D);
	}

	private void stopNavigation(ServerPlayer player) {
		if (navigation != null) {
			replansSpent += navigation.stallReplans();
			navigation.cancel(player);
		}
		navigation = null;
		navigationTarget = null;
	}

	private static int countMatching(ServerPlayer player, ItemStack identity) {
		int count = 0;
		for (int slot = 0; slot < player.getInventory().getContainerSize(); slot++) {
			ItemStack stack = player.getInventory().getItem(slot);
			if (!stack.isEmpty() && ItemStack.isSameItemSameComponents(stack, identity)) count += stack.getCount();
		}
		return count;
	}

	static boolean remainsInDimension(ResourceKey<Level> startingDimension, ResourceKey<Level> currentDimension) {
		return ServerNavigationController.remainsInDimension(startingDimension, currentDimension);
	}

	static boolean awaitingDropLanding(TickResult result, boolean onGround, boolean noGravity, boolean inFluid) {
		return result.state() == State.FAILED && result.reasonCode().equals("NO_STANDABLE_PATH")
				&& !onGround && !noGravity && !inFluid;
	}

	/** Out of view now, and still in the air when last seen. */
	private boolean fellOutOfSight(ServerPlayer player) {
		var known = dev.agaminggod.mineagen.server.perception.ObservedDrops.recall(player, item.getUUID());
		return known != null && !known.landed() && known.tick() < player.level().getGameTime();
	}

	/**
	 * Where a drop last seen in the air lies now, as a player reckons it: straight down on the first ground the body has seen.
	 * Without this a drop that fell behind the lip of a hole stays in reach of the lip, and the body waits there for nothing.
	 * Over unseen ground, lava, fire or deep water it stays where it was seen.
	 */
	static Vec3 settled(Vec3 seen, MinecraftNavigationWorld world) {
		int x = net.minecraft.util.Mth.floor(seen.x), y = net.minecraft.util.Mth.floor(seen.y), z = net.minecraft.util.Mth.floor(seen.z);
		for (int feet = y; feet >= y - SETTLE_BLOCKS; feet--) {
			if (world.cellAt(x, feet, z) != dev.agaminggod.mineagen.client.navigation.WalkabilityView.Cell.CLEAR) return seen;
			double ground = world.supportHeight(new dev.agaminggod.mineagen.client.navigation.GridPosition(x, feet, z), seen.x, seen.z);
			// A drop is a quarter block wide: with its centre just past a rim it still comes to rest on the rim.
			for (int corner = 0; corner < 4; corner++) {
				double cornerX = seen.x + ((corner & 1) == 0 ? -DROP_HALF_WIDTH : DROP_HALF_WIDTH);
				double cornerZ = seen.z + ((corner & 2) == 0 ? -DROP_HALF_WIDTH : DROP_HALF_WIDTH);
				int cellX = net.minecraft.util.Mth.floor(cornerX), cellZ = net.minecraft.util.Mth.floor(cornerZ);
				if ((cellX == x && cellZ == z) || world.cellAt(cellX, feet, cellZ) != dev.agaminggod.mineagen.client.navigation.WalkabilityView.Cell.CLEAR) continue;
				double rim = world.supportHeight(new dev.agaminggod.mineagen.client.navigation.GridPosition(cellX, feet, cellZ), cornerX, cornerZ);
				if (rim <= seen.y && !(ground >= rim)) ground = rim;
			}
			if (Double.isFinite(ground)) return ground < seen.y ? new Vec3(seen.x, ground, seen.z) : seen;
		}
		return seen;
	}

	private static AABB pickupRegion(ServerPlayer player, Vec3 currentTarget) {
		AABB knownBounds = new AABB(currentTarget.x - 0.125D, currentTarget.y, currentTarget.z - 0.125D,
				currentTarget.x + 0.125D, currentTarget.y + 0.25D, currentTarget.z + 0.125D);
		return pickupStandingRegion(player.getBoundingBox(), player.position(), knownBounds);
	}

	static AABB pickupStandingRegion(AABB playerBounds, Vec3 playerPosition, AABB itemBounds) {
		// Player#aiStep checks entities against its bounds inflated by (1, 0.5, 1).
		// Invert that intersection to obtain legal feet positions, including beside
		// a drop under a canopy. Navigation still requires support and body clearance.
		AABB relative = playerBounds.move(playerPosition.scale(-1.0D)).inflate(1.0D, 0.5D, 1.0D);
		return new AABB(Math.nextUp(itemBounds.minX - relative.maxX), Math.nextUp(itemBounds.minY - relative.maxY), Math.nextUp(itemBounds.minZ - relative.maxZ),
				Math.nextDown(itemBounds.maxX - relative.minX), Math.nextDown(itemBounds.maxY - relative.minY), Math.nextDown(itemBounds.maxZ - relative.minZ));
	}

	static long remainingNavigationTimeout(long timeoutMs, long elapsedMs) {
		if (timeoutMs <= 0L || elapsedMs < 0L) throw new IllegalArgumentException("invalid timeout state");
		return Math.max(1L, timeoutMs - elapsedMs);
	}

	static <T> T replaceNavigation(T current, Consumer<T> stop, Supplier<T> replacement) {
		Objects.requireNonNull(stop, "navigation stop must not be null");
		Objects.requireNonNull(replacement, "navigation replacement must not be null");
		if (current != null) stop.accept(current);
		return Objects.requireNonNull(replacement.get(), "navigation replacement returned null");
	}
}
