package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.perception.ObservationVisibility;
import dev.agaminggod.mineagen.server.perception.ObservedDrops;
import dev.agaminggod.mineagen.server.perception.PickupReceipts;
import dev.agaminggod.mineagen.server.runtime.InventoryRoom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.function.BiPredicate;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.phys.Vec3;

/**
 * The optional {@code collect:true} after a kill: walks to each drop the player saw fall by pick_up_item's route, and
 * reports what it took or why a drop was left (burning, no room, no route, out of time).
 */
public final class KillDropCollector {
	public static final long COLLECT_BUDGET_MS = 15_000L;
	private final ArrayDeque<UUID> pending;
	private final BiPredicate<ServerPlayer, Entity> mayTake;
	private final List<String> notes = new ArrayList<>();
	private final long deadline;
	private final long budgetMs;
	private ServerItemPickupController current;
	private String currentLabel;
	private UUID currentId;
	private BiPredicate<ServerPlayer, net.minecraft.core.BlockPos> mayModify;
	private float healthFloor;
	private ServerTravelController route;
	private long routeTick;
	private final java.util.Set<UUID> built = new java.util.HashSet<>();
	private boolean crouched;
	private java.util.function.Predicate<ServerPlayer> mayDrop;
	private boolean ownBreaks;
	private java.util.Set<String> keep = java.util.Set.of();
	private int roomStacks;
	private boolean refuseLavaGaps, refuseGaps;
	private final java.util.Set<net.minecraft.core.BlockPos> doorsLeftOpen = new java.util.LinkedHashSet<>();
	/** A drop over an edge: the walk stops at the brink, the body looks down at it as a player does, then walks again. */
	private UUID lookingDown;
	private int lookTicks;
	/** The step up to the brink before the look down: from 1.5 blocks back the edge hides the floor below. */
	private ServerNavigationController brinkStep;
	private boolean brinkTried;
	private final java.util.Set<UUID> lookedDown = new java.util.HashSet<>();
	static final int LOOK_DOWN_TICKS = 15;
	/** A drop at least this far below the feet is "over an edge". */
	static final double BELOW_FEET = 0.9D;

	public KillDropCollector(Collection<UUID> drops, BiPredicate<ServerPlayer, Entity> mayTake, long nowEpochMs) {
		this(drops, mayTake, nowEpochMs, COLLECT_BUDGET_MS);
	}

	/** A shorter collect time, for the owed pass that must also walk back inside its rule's limit. */
	public KillDropCollector(Collection<UUID> drops, BiPredicate<ServerPlayer, Entity> mayTake, long nowEpochMs, long budgetMs) {
		this.pending = new ArrayDeque<>(drops);
		this.mayTake = mayTake;
		this.deadline = nowEpochMs + budgetMs;
		this.budgetMs = budgetMs;
	}

	public KillDropCollector crouched(boolean crouched) {
		this.crouched = crouched;
		return this;
	}

	/** Each drop's walk never crosses lava: a gap floored by lava is not jumped, so the drop is left rather than crossed for. */
	public KillDropCollector refusingLavaGaps() {
		this.refuseLavaGaps = true;
		return this;
	}

	/** Gates and doors the walks opened and left open. */
	java.util.Set<net.minecraft.core.BlockPos> doorsLeftOpen() {
		return doorsLeftOpen;
	}

	/** Each drop's walk goes round gaps instead of jumping them. */
	KillDropCollector refusingGaps(boolean refuse) {
		this.refuseGaps = refuse;
		return this;
	}

	/** Q-drop up to {@link #ROOM_STACKS} junk stacks when a drop does not fit. */
	public KillDropCollector makingRoom(java.util.function.Predicate<ServerPlayer> mayDrop) {
		this.mayDrop = mayDrop;
		return this;
	}

	/** The drops are the body's own mined blocks (mine_vein), not a fight's loot: only body.junkRoom's rule throws for them. */
	public KillDropCollector ownBreaks(java.util.Set<String> keep) {
		this.ownBreaks = true;
		this.keep = keep;
		return this;
	}

	/** A model-chosen moving count skill can open a known route; ordinary single pickups keep their own contract. */
	public KillDropCollector buildingRoutes(BiPredicate<ServerPlayer, net.minecraft.core.BlockPos> mayModify, float healthFloor) {
		this.mayModify = mayModify;
		this.healthFloor = healthFloor;
		return this;
	}

	/** Null while walking to a drop; the summary once every drop was taken or left. */
	public String tick(ServerPlayer player, long nowEpochMs) {
		while (true) {
			if (lookingDown != null && !brinkTried) {
				Entity seenDrop = ((net.minecraft.server.level.ServerLevel) player.level()).getEntity(lookingDown);
				if (brinkStep == null) {
					Vec3 brink = seenDrop instanceof ItemEntity drop && drop.isAlive() ? brink(player, drop.position()) : null;
					if (brink == null) brinkTried = true;
					else brinkStep = new ServerNavigationController(brink, 0.25D, false, nowEpochMs, 4_000L, false).crouched(true);
				}
				if (brinkStep != null) {
					ServerController.TickResult stepped = brinkStep.tick(player, nowEpochMs);
					if (stepped.state() == ServerController.State.RUNNING) return null;
					brinkStep.cancel(player);
					brinkStep = null;
					brinkTried = true;
				}
			}
			if (lookingDown != null) {
				Entity entity = ((net.minecraft.server.level.ServerLevel) player.level()).getEntity(lookingDown);
				if (entity instanceof ItemEntity item && item.isAlive() && nowEpochMs < deadline - 1000L && lookTicks++ < LOOK_DOWN_TICKS) {
					boolean aimed = ServerLookController.turnToward(player, item.position().add(0.0D, 0.1D, 0.0D));
					if (!aimed || lookTicks < 4) return null;
					// Read the ground under and around the drop from this pose, so the walk finds it seen (SeenTerrain keeps it 10 s).
					var seen = dev.agaminggod.mineagen.server.perception.SeenTerrain.of(player);
					int x = net.minecraft.util.Mth.floor(item.getX()), y = net.minecraft.util.Mth.floor(item.getY()), z = net.minecraft.util.Mth.floor(item.getZ());
					for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) for (int dy = -2; dy <= 2; dy++) seen.known(x + dx, y + dy, z + dz);
					if (ObservationVisibility.canSeeEntity(player, item)) ObservedDrops.remember(player, item);
				}
				notes.add("looked down over the edge at " + ObservedDrops.describe(player, lookingDown));
				pending.addFirst(lookingDown);
				lookingDown = null;
			}
			if (route != null) {
				long tick = player.level().getGameTime();
				if (tick - routeTick > 1L) route.resumed(player);
				routeTick = tick;
				ServerController.TickResult result = route.tick(player, nowEpochMs);
				if (result.state() == ServerController.State.RUNNING) return null;
				route.cancel(player);
				route = null;
				notes.add("built pickup route: " + result.reasonCode());
				if (result.state() == ServerController.State.SUCCEEDED) pending.addFirst(currentId);
			}
			if (current != null) {
				ServerController.TickResult result = current.tick(player, nowEpochMs);
				if (result.state() == ServerController.State.RUNNING) return null;
				current.cancel(player);
				if (current.doorLeftOpen() != null) doorsLeftOpen.add(current.doorLeftOpen());
				roomStacks += current.thrownForRoom().size();
				var lastSeen = ObservedDrops.recall(player, currentId);
				if (mayModify != null && lastSeen != null && LedgeFetch.NO_WAY.contains(result.reasonCode())
						&& deadline - nowEpochMs > 1000L && built.add(currentId)) {
					var at = lastSeen.position();
					route = new ServerTravelController(at.x, at.y, at.z, 1.0D, deadline - nowEpochMs,
							true, null, healthFloor, mayModify, nowEpochMs).routeLeg();
					routeTick = player.level().getGameTime();
					current = null;
					continue;
				}
				Entity still = result.state() == ServerController.State.SUCCEEDED ? null
						: ((net.minecraft.server.level.ServerLevel) player.level()).getEntity(currentId);
				if (still instanceof ItemEntity fallen && fallen.isAlive() && fallen.getY() < player.getY() - BELOW_FEET
						&& deadline - nowEpochMs > 2000L && lookedDown.add(currentId)) {
					notes.add("walk to " + currentLabel + " stopped: " + result.reasonCode());
					lookingDown = currentId;
					lookTicks = 0;
					brinkTried = false;
					current = null;
					continue;
				}
				notes.add(result.state() == ServerController.State.SUCCEEDED ? "picked up " + currentLabel
								+ (current.thrownForRoom().isEmpty() ? "" : " (made room: dropped " + String.join(", ", current.thrownForRoom()) + ")")
						: "left " + currentLabel + ": " + result.reasonCode() + " (" + result.message() + ")");
				current = null;
			}
			UUID id = pending.poll();
			if (id == null) return notes.isEmpty() ? "no drop was seen to collect" : String.join("; ", notes);
			Entity entity = ((net.minecraft.server.level.ServerLevel) player.level()).getEntity(id);
			if (!(entity instanceof ItemEntity item) || !item.isAlive() || item.getItem().isEmpty()) {
				notes.add(PickupReceipts.collected(player, id) > 0 ? "picked up " + ObservedDrops.describe(player, id) + " on the way"
						: "left " + ObservedDrops.describe(player, id) + ": it is gone (burnt, despawned, taken, or merged into a drop beside it)");
				continue;
			}
			String label = item.getItem().getCount() + "x " + BuiltInRegistries.ITEM.getKey(item.getItem().getItem()) + " uuid=" + id;
			if (ObservationVisibility.canSeeEntity(player, item)) ObservedDrops.remember(player, item);
			if (item.getItem().is(net.minecraft.world.item.Items.BLAZE_ROD) && item.onGround() && item.getY() > player.getY() + 0.6D) {
				notes.add("left " + label + ": on a ledge above the feet");
				continue;
			}
			String below = ServerFightController.burnsBelow(player, item.position());
			if (below.contains("burns")) { notes.add("left " + label + ":" + below); continue; }
			if (mayTake != null && !mayTake.test(player, item)) { notes.add("left " + label + ": PROTECTION_DENIED"); continue; }
			long left = deadline - nowEpochMs;
			if (left <= 0L) { notes.add("left " + label + ": the " + budgetMs / 1000 + " s collect time ran out"); continue; }
			// Its own mined blocks: the walk throws the junk once it stands at the drop. Thrown here, it can be back in the bag by then.
			boolean roomAtDrop = ownBreaks && mayDrop != null && roomStacks < ROOM_STACKS && hasJunkFor(player, item.getItem(), keep);
			if (!roomAtDrop && !InventoryRoom.canTake(player, item.getItem())) {
				String room = makeRoom(player, item.getItem());
				if (room != null) notes.add(room);
				if (!InventoryRoom.canTake(player, item.getItem())) { notes.add("left " + label + ": INVENTORY_FULL"); continue; }
			}
			current = new ServerItemPickupController(player, item, nowEpochMs, left).crouched(crouched).refusesGapJumps(refuseGaps);
			if (refuseLavaGaps) current.refusesLavaGapJumps();
			if (ownBreaks) current.makingRoom(mayDrop, keep).roomStacks(ROOM_STACKS - roomStacks);
			currentLabel = label;
			currentId = id;
		}
	}

	/** Junk a player throws away for loot, the dig_to discard list (ServerDigController's hints). */
	public static final java.util.Set<String> JUNK = java.util.Set.of("minecraft:cobblestone", "minecraft:cobbled_deepslate", "minecraft:diorite",
			"minecraft:andesite", "minecraft:granite", "minecraft:tuff", "minecraft:dirt", "minecraft:gravel");
	/** Junk blocks kept for pillars, bridges and shelters, all kinds together. */
	static final int KEEP_BLOCKS = 16;
	/** Stones a furnace, stone tools and the End's pillars are made of: with body.junkRoom on, this many of them stay. */
	static final int KEEP_STONE = 64;
	private static final java.util.Set<String> CRAFT_STONE = java.util.Set.of("minecraft:cobblestone", "minecraft:cobbled_deepslate");
	/** Stacks one collector run may throw away. */
	static final int ROOM_STACKS = 2;

	/**
	 * The main-inventory slot to Q-drop for room, or -1: the smallest junk stack that still leaves {@link #KEEP_BLOCKS}
	 * for building, never to take junk (one block kind for another is no gain).
	 */
	static int junkSlot(String[] ids, int[] counts, String collecting) {
		return junkSlot(ids, counts, collecting, JUNK);
	}

	/** As {@link #junkSlot(String[], int[], String)} over {@code junkKinds}: dig_to throws only what its caller named. */
	static int junkSlot(String[] ids, int[] counts, String collecting, java.util.Set<String> junkKinds) {
		return junkSlot(ids, counts, collecting, junkKinds, junkKinds, false);
	}

	/**
	 * {@code buildKinds} count toward the blocks kept for building; only {@code junkKinds} are thrown. {@code keepNeeds}
	 * also keeps {@link #KEEP_STONE} of the stone crafts take, and {@link #KEEP_BLOCKS} gravel while the body carries no flint.
	 */
	static int junkSlot(String[] ids, int[] counts, String collecting, java.util.Set<String> junkKinds, java.util.Set<String> buildKinds, boolean keepNeeds) {
		if (collecting == null || junkKinds.contains(collecting)) return -1;
		int junk = 0;
		int stone = 0;
		int gravel = 0;
		boolean flint = false;
		for (int slot = 0; slot < Math.min(36, ids.length); slot++) {
			if (ids[slot] == null) continue;
			if (buildKinds.contains(ids[slot])) junk += counts[slot];
			if (CRAFT_STONE.contains(ids[slot])) stone += counts[slot];
			if (ids[slot].equals("minecraft:gravel")) gravel += counts[slot];
			if (ids[slot].equals("minecraft:flint") || ids[slot].equals("minecraft:flint_and_steel")) flint = true;
		}
		int best = -1;
		for (int slot = 0; slot < Math.min(36, ids.length); slot++) {
			String id = ids[slot];
			if (id == null || counts[slot] <= 0 || !junkKinds.contains(id) || junk - counts[slot] < KEEP_BLOCKS) continue;
			if (keepNeeds && CRAFT_STONE.contains(id) && stone - counts[slot] < KEEP_STONE) continue;
			if (keepNeeds && !flint && id.equals("minecraft:gravel") && gravel - counts[slot] < KEEP_BLOCKS) continue;
			if (best < 0 || counts[slot] < counts[best]) best = slot;
		}
		return best;
	}

	/** Whether dig_to, travel_to, mine_vein and pick_up_item throw junk for room as loot pickup does (switch body.junkRoom). */
	public static boolean junkRoom() {
		return dev.agaminggod.mineagen.server.Switches.get("body.junkRoom");
	}

	/** The items an order names in {@code keep}: what it is collecting, never thrown and never left on the ground. */
	public static java.util.Set<String> kept(com.google.gson.JsonObject arguments) {
		var kept = new java.util.HashSet<String>();
		if (arguments.has("keep")) for (var id : arguments.getAsJsonArray("keep")) kept.add(id.getAsString().contains(":") ? id.getAsString() : "minecraft:" + id.getAsString());
		return java.util.Set.copyOf(kept);
	}

	/** Whether the body still needs a piece of this junk: under a furnace's worth of stone, or gravel with no flint yet. */
	static boolean needed(String id, String[] ids, int[] counts) {
		int held = 0;
		for (int slot = 0; slot < Math.min(36, ids.length); slot++) {
			if (ids[slot] == null) continue;
			if (id.equals("minecraft:gravel") && (ids[slot].equals("minecraft:flint") || ids[slot].equals("minecraft:flint_and_steel"))) return false;
			if (CRAFT_STONE.contains(id) ? CRAFT_STONE.contains(ids[slot]) : ids[slot].equals(id)) held += counts[slot];
		}
		return (CRAFT_STONE.contains(id) || id.equals("minecraft:gravel")) && held < KEEP_BLOCKS;
	}

	/** Whether {@link #throwJunk} would find a stack to throw for {@code wanted}, with body.junkRoom's rule. */
	public static boolean hasJunkFor(ServerPlayer player, net.minecraft.world.item.ItemStack wanted, java.util.Set<String> keep) {
		String[] ids = new String[36];
		int[] counts = new int[36];
		readSlots(player, ids, counts);
		String wantedId = BuiltInRegistries.ITEM.getKey(wanted.getItem()).toString();
		return junkSlot(ids, counts, wantedId, junkBut(wantedId, keep), JUNK, true) >= 0;
	}

	/** Junk kinds that may go for an asked-for item, which may itself be junk (cobblestone from a named vein). */
	static java.util.Set<String> junkBut(String wantedId) {
		return junkBut(wantedId, java.util.Set.of());
	}

	/** As {@link #junkBut(String)}, less what the order is collecting. */
	static java.util.Set<String> junkBut(String wantedId, java.util.Set<String> keep) {
		if (!JUNK.contains(wantedId) && keep.isEmpty()) return JUNK;
		var others = new java.util.HashSet<>(JUNK);
		others.remove(wantedId);
		others.removeAll(keep);
		return others;
	}

	private static void readSlots(ServerPlayer player, String[] ids, int[] counts) {
		for (int slot = 0; slot < 36; slot++) {
			var stack = player.getInventory().getItem(slot);
			ids[slot] = stack.isEmpty() ? null : BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
			counts[slot] = stack.getCount();
		}
	}

	/** Throws junk stacks until the drop fits, at most {@link #ROOM_STACKS} a run; the note says what went, or null. */
	private String makeRoom(ServerPlayer player, net.minecraft.world.item.ItemStack wanted) {
		if (ownBreaks || mayDrop == null || !mayDrop.test(player)) return null;
		var cause = dev.agaminggod.mineagen.server.runtime.ItemDropLedger.Cause.KILL_DROP;
		List<String> dropped = !junkRoom() ? List.of()
				: throwJunk(player, wanted, ROOM_STACKS - roomStacks, junkBut("", keep), true, cause);
		// Loot a fight won is worth the smallest junk stack even when every stack is one the rule above would keep.
		if (dropped.isEmpty()) dropped = throwJunk(player, wanted, ROOM_STACKS - roomStacks, JUNK, false, cause);
		roomStacks += dropped.size();
		return dropped.isEmpty() ? null : "made room: dropped " + String.join(", ", dropped);
	}

	/** Q-drops the smallest {@code junkKinds} stacks until {@code wanted} fits, at most {@code most}; what went, one entry a stack. */
	static List<String> throwJunk(ServerPlayer player, net.minecraft.world.item.ItemStack wanted, int most, java.util.Set<String> junkKinds, boolean keepNeeds,
			dev.agaminggod.mineagen.server.runtime.ItemDropLedger.Cause cause) {
		List<String> dropped = new ArrayList<>();
		String wantedId = BuiltInRegistries.ITEM.getKey(wanted.getItem()).toString();
		var inventory = player.getInventory();
		while (dropped.size() < most && !InventoryRoom.canTake(player, wanted)) {
			String[] ids = new String[36];
			int[] counts = new int[36];
			readSlots(player, ids, counts);
			int slot = junkSlot(ids, counts, wantedId, junkKinds, JUNK, keepNeeds);
			if (slot < 0) break;
			var removed = inventory.removeItem(slot, counts[slot]);
			if (removed.isEmpty()) break;
			// As a Q drop: thrown ahead, owned by the body (AdvancedInteractionService.drop does the same).
			if (dev.agaminggod.mineagen.server.runtime.ItemDropLedger.record(player, cause,
					dev.agaminggod.mineagen.compat.McCompat.drop(player, removed, true, true)) == null) {
				inventory.setItem(slot, removed);
				break;
			}
			dropped.add(counts[slot] + "x " + ids[slot]);
		}
		return dropped;
	}

	/** collect:false: the body does not leave to collect while a hostile is within this many blocks. */
	public static final double CLEAR_RANGE = 16.0D;

	/** The nearest hostile within {@link #CLEAR_RANGE} in clear sight or that hurt the body in 3 s; null when clear. */
	public static String hostileNear(ServerPlayer player) {
		net.minecraft.world.entity.LivingEntity hurtBy = player.getLastHurtByMob();
		boolean recent = hurtBy != null && hurtBy.isAlive() && player.tickCount - player.getLastHurtByMobTimestamp() <= 60;
		net.minecraft.world.entity.Mob nearest = null;
		double best = Double.POSITIVE_INFINITY;
		for (net.minecraft.world.entity.Mob mob : player.level().getEntitiesOfClass(net.minecraft.world.entity.Mob.class,
				player.getBoundingBox().inflate(CLEAR_RANGE), mob -> mob.isAlive()
						&& dev.agaminggod.mineagen.server.perception.ThreatPerception.isHostileTo(mob, player))) {
			double distance = player.distanceTo(mob);
			if (distance > CLEAR_RANGE || distance >= best) continue;
			// A clear line, not only the view cone: a player knows the blaze it just turned from is there (and hears it).
			if (!(recent && mob == hurtBy) && !player.hasLineOfSight(mob)) continue;
			best = distance;
			nearest = mob;
		}
		return nearest == null ? null : String.format(java.util.Locale.ROOT, "%s %.1f blocks away", BuiltInRegistries.ENTITY_TYPE.getKey(nearest.getType()), best);
	}

	public boolean walking() {
		return current != null || route != null;
	}

	public void cancel(ServerPlayer player) {
		if (route != null) route.cancel(player);
		route = null;
		if (current != null) current.cancel(player);
		current = null;
		lookingDown = null;
		if (brinkStep != null) { brinkStep.cancel(player); brinkStep = null; }
	}

	/** The last spot on the body's floor toward a drop below, 0.3 short of the edge; null if no edge within 4 blocks. */
	private static Vec3 brink(ServerPlayer player, Vec3 drop) {
		double dx = drop.x - player.getX(), dz = drop.z - player.getZ();
		double length = Math.hypot(dx, dz);
		if (length < 0.5D) return null;
		int floor = net.minecraft.util.Mth.floor(player.getY() - 0.5D);
		var seen = dev.agaminggod.mineagen.server.perception.SeenTerrain.of(player);
		Vec3 last = null;
		for (double along = 0.25D; along <= Math.min(length, 4.0D); along += 0.25D) {
			double x = player.getX() + dx / length * along, z = player.getZ() + dz / length * along;
			var under = seen.known(net.minecraft.util.Mth.floor(x), floor, net.minecraft.util.Mth.floor(z));
			if (under == null || under.getCollisionShape(player.level(), new net.minecraft.core.BlockPos(net.minecraft.util.Mth.floor(x), floor, net.minecraft.util.Mth.floor(z))).isEmpty()) {
				if (last == null) return null;
				return last;
			}
			last = new Vec3(x - dx / length * 0.3D, player.getY(), z - dz / length * 0.3D);
		}
		return null;
	}
}
