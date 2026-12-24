package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.perception.ObservationVisibility;
import dev.agaminggod.mineagen.server.perception.ObservedDrops;
import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import dev.agaminggod.mineagen.server.runtime.InventoryRoom;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.projectile.FishingHook;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * animal job fish (switch work.fishing): stands where it has open water ahead, throws the rod, reels in when it sees the
 * bobber pulled under, and stops at the asked number, at nightfall, when the last rod breaks or the bag is full.
 */
public final class ServerFishController extends ServerChoreController {
	private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger("Mineagen/animals");
	private static final int DEFAULT_COUNT = 3;
	/** A bite needs up to 34 s under open sky and twice that under a roof. */
	private static final int LONGEST_WAIT_TICKS = 1_500;
	private static final int FLIGHT_TICKS = 60, LANDING_TICKS = 40;
	/** A person needs about a quarter of a second to see it and press; a bite lasts one to two seconds. */
	private static final int REACTION_TICKS = 5;
	private static final int MOST_WATER = 200;
	private static final int MOST_LOST = 5;

	private final Consumer<ServerPlayer> useRod;
	private final String kind;
	private final int asked;
	private final Map<String, Integer> caught = new LinkedHashMap<>();
	/** Water a throw missed or nothing bit in. */
	private final Set<BlockPos> bad = new HashSet<>();
	private BlockPos spot, water;
	private float pitch;
	private int thrownAt = -1, floated, biteAt = -1, reeledAt = -1, throwsMade, lost, lostInARow;
	private Map<String, Integer> bag = Map.of();
	private Set<UUID> lying = Set.of();
	private Vec3 bobber;
	private boolean fetched, startedAtNight, first = true;

	ServerFishController(AnimalJobs.Order order, String kind, long now, FarmJobs.Hands hands, Consumer<ServerPlayer> useRod) {
		super(order.to(), order.radius(), order.timeoutMs(), now, hands);
		this.useRod = useRod;
		this.kind = kind;
		this.asked = order.count() == null ? DEFAULT_COUNT : order.count();
		LOGGER.info("FISH {} count={} to={}", kind == null ? "any" : kind, asked, order.to());
	}

	@Override
	String timeoutCode() {
		return "ANIMAL_TIMEOUT";
	}

	@Override
	void scan(ServerPlayer player) {
	}

	@Override
	TickResult next(ServerPlayer player, long now) {
		if (first) {
			first = false;
			startedAtNight = night(player);
		}
		if (reeledAt >= 0) return land(player, now);
		if (fish() >= asked) return finish(player, now);
		if (!startedAtNight && night(player)) return stop(player, "NIGHT", "Night falls: fishing stops, monsters come out");
		FishingHook hook = player.fishing;
		if (hook != null && thrownAt >= 0) return watch(player, hook);
		if (thrownAt >= 0) {
			// The line is gone without a click.
			bad.add(water);
			missed();
			return running();
		}
		if (!hold(player, ServerFishController::rod)) return stop(player, "NO_ROD", throwsMade == 0 ? "No fishing rod in the bag: obtain fishing_rod first (3 sticks, 2 string)" : "The fishing rod broke and there is no other");
		if (!InventoryRoom.canTake(player, new ItemStack(Items.COD))) return stop(player, "INVENTORY_FULL", "No room in the bag for a fish");
		if (water == null && !aim(player)) {
			if (spot != null && (walksFor(spot) >= 3 || player.position().distanceTo(Vec3.atBottomCenterOf(spot)) <= 0.8D)) skip(spot, "no open water to throw at");
			spot = shore(player);
			return spot == null ? null : walkTo(player, spot, Vec3.atBottomCenterOf(spot), 0.4D, now);
		}
		Vec3 eye = player.getEyePosition();
		double yaw = Math.atan2(water.getZ() + 0.5D - eye.z, water.getX() + 0.5D - eye.x), flat = Math.cos(Math.toRadians(pitch)) * 8.0D;
		if (!readyToClick(player, eye.add(Math.cos(yaw) * flat, -Math.sin(Math.toRadians(pitch)) * 8.0D, Math.sin(yaw) * flat))) return running();
		useRod.accept(player);
		clicked(player, true);
		throwsMade++;
		thrownAt = player.tickCount;
		floated = 0;
		biteAt = -1;
		return running();
	}

	/** The line is out: waits for the bobber to go under, and gives a throw up that lies dry, hangs on something or gets no bite. */
	private TickResult watch(ServerPlayer player, FishingHook hook) {
		int out = player.tickCount - thrownAt;
		if (hook.isInWater()) floated++;
		if (biteAt < 0 && FishPlan.bites(floated, hook.getDeltaMovement().y)) biteAt = player.tickCount;
		boolean bite = biteAt >= 0 && player.tickCount - biteAt >= REACTION_TICKS;
		boolean dry = !hook.isInWater() && (hook.onGround() || floated == 0 && out > FLIGHT_TICKS), slow = out > LONGEST_WAIT_TICKS;
		if (!bite && !dry && !slow && hook.getHookedIn() == null) return running();
		if (!bite) bad.add(water);
		bobber = hook.position();
		bag = bag(player);
		lying = near(player, bobber).stream().map(Entity::getUUID).collect(Collectors.toSet());
		useRod.accept(player);
		clicked(player, true);
		if (bite) reeledAt = player.tickCount;
		else missed();
		fetched = false;
		return running();
	}

	/** The catch flies to the body; what falls short on dry ground is picked up. */
	private TickResult land(ServerPlayer player, long now) {
		if (reeledAt == player.tickCount) return running();
		int more = 0;
		for (Map.Entry<String, Integer> item : bag(player).entrySet()) {
			int gained = item.getValue() - bag.getOrDefault(item.getKey(), 0);
			if (gained <= 0) continue;
			caught.merge(item.getKey(), gained, Integer::sum);
			more += gained;
		}
		if (more == 0) {
			List<ItemEntity> flying = near(player, bobber).stream().filter(item -> !lying.contains(item.getUUID())).toList();
			for (ItemEntity item : flying) if (ObservationVisibility.canSeeEntity(player, item)) ObservedDrops.remember(player, item, ObservedDrops.Source.BREAK);
			if (player.tickCount - reeledAt < LANDING_TICKS) return running();
			if (!fetched) {
				fetched = true;
				for (ItemEntity item : flying) if (item.onGround() && !item.isInWater()) drops.add(item.getUUID());
				if (collectDrops(player, now)) return running();
			}
			lost++;
			lostInARow++;
			for (ItemEntity item : flying) {
				if (!InventoryRoom.canTake(player, item.getItem())) return stop(player, "INVENTORY_FULL", "No room in the bag for the " + itemId(item.getItem()).replace("minecraft:", "") + " just caught");
			}
			if (lostInARow >= MOST_LOST) return stop(player, "NO_WATER", MOST_LOST + " catches in a row fell where the body could not get them: fish from another shore");
		} else {
			lostInARow = 0;
		}
		LOGGER.info("FISH {} caught={} of {} throws={} lost={}", more > 0 ? "landed" : "got away", caught, asked, throwsMade, lost);
		reeledAt = -1;
		missed();
		return running();
	}

	/** Back to choosing: the next throw is aimed anew. */
	private void missed() {
		thrownAt = -1;
		water = null;
	}

	/** Picks the water to throw at from here, the most open first; false when none is in range and sight. */
	private boolean aim(ServerPlayer player) {
		Vec3 eye = player.getEyePosition();
		SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
		List<BlockPos> cells = new ArrayList<>();
		int reach = (int) Math.ceil(FishPlan.FARTHEST);
		BlockPos feet = player.blockPosition();
		for (int dx = -reach; dx <= reach; dx++) for (int dz = -reach; dz <= reach; dz++) for (int dy = -5; dy <= 0; dy++) {
			BlockPos at = feet.offset(dx, dy, dz);
			double ahead = ahead(eye, at);
			if (ahead >= FishPlan.NEAREST && ahead <= FishPlan.FARTHEST && !bad.contains(at) && surface(player, seen, at)) cells.add(at);
		}
		Map<BlockPos, Integer> open = cells.stream().collect(Collectors.toMap(at -> at, at -> room(player, seen, at)));
		cells.sort(Comparator.comparingInt((BlockPos at) -> -open.get(at)).thenComparingDouble(at -> Math.abs(ahead(eye, at) - 4.5D)));
		for (BlockPos at : cells.subList(0, Math.min(24, cells.size()))) {
			Vec3 top = new Vec3(at.getX() + 0.5D, at.getY() + 0.9D, at.getZ() + 0.5D);
			float down = FishPlan.pitch(ahead(eye, at), eye.y - top.y);
			if (Float.isNaN(down) || player.level().clip(new ClipContext(eye, top, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player)).getType() != HitResult.Type.MISS) continue;
			water = at;
			pitch = down;
			return true;
		}
		return false;
	}

	/** The nearest seen dry ground with open water in range of a throw; null when none is left. */
	private BlockPos shore(ServerPlayer player) {
		SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
		List<BlockPos> waters = new ArrayList<>(), ground = new ArrayList<>();
		for (int dx = -radius; dx <= radius; dx++) for (int dz = -radius; dz <= radius; dz++) for (int dy = -8; dy <= 6; dy++) {
			BlockPos at = center.offset(dx, dy, dz);
			if (!bad.contains(at) && surface(player, seen, at)) waters.add(at);
			else if (firm(player, at)) ground.add(at);
		}
		Comparator<BlockPos> nearest = Comparator.comparingDouble(at -> Vec3.atBottomCenterOf(at).distanceToSqr(player.position()));
		waters.sort(nearest);
		List<BlockPos> close = waters.subList(0, Math.min(MOST_WATER, waters.size()));
		if (close.isEmpty()) return null;
		return ground.stream().filter(at -> !skipped.containsKey(at) && close.stream().anyMatch(cell -> inThrow(at, cell))).sorted(nearest)
				.filter(at -> stands(player, at)).findFirst().orElse(null);
	}

	/** Whether it is worth asking if the body has seen ground here: saves the sight checks everywhere else. */
	private static boolean firm(ServerPlayer player, BlockPos feet) {
		return player.level().hasChunk(feet.getX() >> 4, feet.getZ() >> 4) && player.level().getBlockState(feet.below()).isFaceSturdy(player.level(), feet.below(), Direction.UP)
				&& player.level().getBlockState(feet).getCollisionShape(player.level(), feet).isEmpty();
	}

	private static boolean inThrow(BlockPos feet, BlockPos water) {
		double ahead = Math.hypot(feet.getX() - water.getX(), feet.getZ() - water.getZ());
		return ahead >= 3.0D && ahead <= 6.0D && feet.getY() > water.getY() && feet.getY() - water.getY() <= 4;
	}

	private static double ahead(Vec3 eye, BlockPos at) {
		return Math.hypot(at.getX() + 0.5D - eye.x, at.getZ() + 0.5D - eye.z);
	}

	/** Seen still water with open air over it. */
	private static boolean surface(ServerPlayer player, SeenTerrain.Reader<BlockState> seen, BlockPos at) {
		// The live block only saves a sight check.
		if (!player.level().hasChunk(at.getX() >> 4, at.getZ() >> 4) || !player.level().getFluidState(at).is(FluidTags.WATER)) return false;
		BlockState state = seen.known(at.getX(), at.getY(), at.getZ());
		return state != null && state.getFluidState().is(FluidTags.WATER) && state.getFluidState().isSource() && state.getCollisionShape(player.level(), at).isEmpty()
				&& open(player, at.above());
	}

	private static int room(ServerPlayer player, SeenTerrain.Reader<BlockState> seen, BlockPos at) {
		int sides = 0;
		for (Direction side : Direction.Plane.HORIZONTAL) if (surface(player, seen, at.relative(side))) sides++;
		return sides;
	}

	private static List<ItemEntity> near(ServerPlayer player, Vec3 bobber) {
		return player.level().getEntitiesOfClass(ItemEntity.class, new AABB(bobber, player.position()).inflate(2.0D), item -> item.isAlive() && !item.getItem().isEmpty());
	}

	private static Map<String, Integer> bag(ServerPlayer player) {
		Map<String, Integer> bag = new LinkedHashMap<>();
		for (int slot = 0; slot < 36; slot++) {
			ItemStack stack = player.getInventory().getItem(slot);
			if (!stack.isEmpty()) bag.merge(itemId(stack), stack.getCount(), Integer::sum);
		}
		return bag;
	}

	private static boolean night(ServerPlayer player) {
		return player.level().dimensionType().hasSkyLight() && FishPlan.night(player.level().getDefaultClockTime());
	}

	/** The caught fish that count. */
	private int fish() {
		return caught.entrySet().stream().filter(item -> kind == null ? FishPlan.FISH.contains(item.getKey()) : kind.equals(item.getKey())).mapToInt(Map.Entry::getValue).sum();
	}

	private String asked() {
		return kind == null ? "fish" : kind.replace("minecraft:", "");
	}

	@Override
	TickResult finish(ServerPlayer player, long now) {
		if (fish() >= asked) {
			cancel(player);
			return TickResult.succeeded("FISH_CAUGHT", facts(player));
		}
		String why = bad.isEmpty() && throwsMade == 0 ? "No open water to throw a rod into seen within " + radius + " blocks of " + cell(center) + " with dry ground beside it"
				: "No water left here that a throw lands in and something bites";
		return stop(player, "NO_WATER", why + leftAlone());
	}

	@Override
	String facts(ServerPlayer player) {
		if (throwsMade == 0) return "";
		String got = caught.entrySet().stream().map(item -> item.getValue() + " " + item.getKey().replace("minecraft:", "")).collect(Collectors.joining(", "));
		return "caught " + (got.isEmpty() ? "nothing" : got) + " (" + fish() + " of " + asked + " " + asked() + ") in " + throwsMade + " throw(s)" + (lost > 0 ? ", " + lost + " got away" : "");
	}

	@Override
	boolean wantsMore(ServerPlayer player) {
		return throwsMade == 0;
	}

	@Override
	double progress() {
		return Math.min(0.99D, fish() / (double) asked);
	}

	/** A player reels the line in before doing something else. */
	@Override
	public void cancel(ServerPlayer player) {
		if (player.isAlive() && player.fishing != null && rod(player.getMainHandItem())) useRod.accept(player);
		super.cancel(player);
	}

	private static boolean rod(ItemStack stack) {
		return stack.is(Items.FISHING_ROD);
	}
}
