package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.WorldMemory;
import dev.agaminggod.mineagen.server.perception.ObservationVisibility;
import dev.agaminggod.mineagen.server.perception.ObservedDrops;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * fetch_things: goes to where a player's things lie (they died there), picks up what it sees, brings it to them and
 * throws all of it in front of them. What it picked up for them is remembered past a danger stop, so the same order
 * carries on, and it never hands over its own things of the same kind.
 */
public final class ServerFetchController implements ServerController {
	/** What the controller needs from the action executor. */
	public interface Hands {
		/** A walk of the ordinary kind that places and digs nothing; y NaN for any height. */
		ServerController walk(double x, double y, double z, double tolerance, long timeoutMs);

		/** The ordinary pickup of one drop; a full bag gives up junk but none of {@code keep}. */
		ServerController pickUp(ServerPlayer player, ItemEntity item, Set<String> keep);

		/** Comes within throwing reach of the player the things belong to. */
		ServerController comeTo(long timeoutMs);

		/** The ordinary Q-drop of one stack; null when thrown, else why not. */
		String drop(ServerPlayer player, int slot, int count);
	}

	/** Further than this the order's time is too short for both ways. */
	static final double MAX_AWAY = 1000.0D;
	/** Things of a death fly a few blocks, water carries them on, and a player names the place from memory. */
	static final double ROUND = 20.0D;
	/** The next thing within this of one just picked up lies in the same trail. */
	static final double TRAIL = 10.0D;
	static final double ARRIVED = 3.0D;
	/** Up to here a place that cannot be reached still counts as arrived: the things may be reachable. */
	static final double ALL_BUT_THERE = 12.0D;
	static final double SAME_PLACE = 8.0D;
	static final int MAX_WALKS = 3;
	static final int THROW_TICKS = 5;
	static final int TAKE_TICKS = 160;
	static final int NAMED = 12;

	private enum Phase { GO, LOOK, PICK, COME, THROW, TAKE }

	/** Things picked up for a player and not handed over yet; kept with the body, so a death ends it. */
	private static final class Errand {
		private final UUID mateId;
		private final Vec3 place;
		private final List<ItemStack> things = new ArrayList<>();
		private boolean swept;

		private Errand(UUID mateId, Vec3 place) {
			this.mateId = mateId;
			this.place = place;
		}
	}

	private static final Map<ServerPlayer, Errand> ERRANDS = WorldMemory.perBody();

	private final Vec3 place;
	private final UUID mateId;
	private final String mateName;
	private final long deadline;
	private final Hands hands;
	private final CombatInputLease input = new CombatInputLease(100);

	private Errand errand;
	private Phase phase = Phase.GO;
	private ServerController step;
	private ItemEntity target;
	private int walks;
	private int look;
	private int ticks;
	private boolean lookedAgain;
	private boolean bagFull;
	private float lastHealth;
	private List<ItemStack> bag = List.of();
	private Vec3 lastPick;
	private final Map<UUID, Vec3> seen = new HashMap<>();
	private final Set<UUID> refused = new HashSet<>();

	private final List<UUID> thrown = new ArrayList<>();
	private List<ItemStack> mateBag = List.of();
	private int thrownCount;

	public ServerFetchController(Vec3 place, UUID mateId, String mateName, long timeoutMs, long startedAt, Hands hands) {
		this.place = Objects.requireNonNull(place, "place must not be null");
		this.mateId = Objects.requireNonNull(mateId, "mateId must not be null");
		this.mateName = Objects.requireNonNull(mateName, "mateName must not be null");
		if (timeoutMs <= 0L) throw new IllegalArgumentException("timeout must be positive");
		this.deadline = startedAt + timeoutMs;
		this.hands = Objects.requireNonNull(hands, "hands must not be null");
	}

	@Override
	public TickResult tick(ServerPlayer player, long now) {
		if (!player.isAlive()) return end(player, TickResult.failed("AGENT_DEAD", "Agent player died" + carrying(), 0.0D));
		if (errand == null) {
			TickResult refusedStart = begin(player);
			if (refusedStart != null) return refusedStart;
		}
		if (now >= deadline) return end(player, TickResult.timedOut("FETCH_TIMED_OUT", "timeoutMs ran out " + where() + carrying() + "; the same order goes on", 0.9D));
		if ((phase == Phase.LOOK || phase == Phase.PICK) && player.getHealth() < lastHealth) {
			return end(player, TickResult.failed("DAMAGE_TAKEN", "Hurt while picking up" + carrying() + "; the same order goes on", 0.5D));
		}
		lastHealth = player.getHealth();
		return switch (phase) {
			case GO -> go(player, now);
			case LOOK -> lookRound(player);
			case PICK -> pick(player, now);
			case COME -> come(player, now);
			case THROW -> throwOne(player);
			case TAKE -> take(player);
		};
	}

	private TickResult begin(ServerPlayer player) {
		Errand known = ERRANDS.get(player);
		boolean theirs = known != null && known.mateId.equals(mateId) && !known.things.isEmpty();
		if (theirs && known.place.distanceTo(place) <= SAME_PLACE) {
			errand = known;
		} else {
			// Another place for the same player: what is already carried for them goes along.
			errand = new Errand(mateId, place);
			if (theirs) errand.things.addAll(known.things);
		}
		ERRANDS.put(player, errand);
		lastHealth = player.getHealth();
		if (errand.swept) {
			phase = Phase.COME;
			return null;
		}
		double away = Math.hypot(player.getX() - place.x, player.getZ() - place.z);
		if (away > MAX_AWAY) {
			return end(player, TickResult.failed("FETCH_TOO_FAR", String.format(Locale.ROOT, "that is %.0f blocks away; travel_to it first, or tell %s it is too far", away, mateName), 0.0D));
		}
		return null;
	}

	private TickResult go(ServerPlayer player, long now) {
		double away = player.position().distanceTo(place);
		if (step == null) {
			if (away <= ARRIVED) return arrived(player);
			// The height a player remembers is often wrong: after one failed walk any height at that spot will do.
			step = hands.walk(place.x, walks == 0 ? place.y : Double.NaN, place.z, ARRIVED - 1.0D, Math.max(1L, deadline - now));
		}
		TickResult result = step.tick(player, now);
		if (result.state() == State.RUNNING) return running();
		dropStep(player);
		if (ServerFollowController.DANGER.contains(result.reasonCode())) return danger(player, result, "On the way there");
		if (result.state() == State.SUCCEEDED) return arrived(player);
		if (++walks < MAX_WALKS) return running();
		if (player.position().distanceTo(place) <= ALL_BUT_THERE) return arrived(player);
		return end(player, TickResult.failed("FETCH_NO_WAY", String.format(Locale.ROOT, "No way on foot to %.0f,%.0f,%.0f, still %.0f blocks off: %s %s",
				place.x, place.y, place.z, player.position().distanceTo(place), result.reasonCode(), result.message()), 0.1D));
	}

	private TickResult arrived(ServerPlayer player) {
		bag = contents(player);
		look = 0;
		phase = Phase.LOOK;
		return running();
	}

	/** Turns all the way round once, noting every drop that comes into view. */
	private TickResult lookRound(ServerPlayer player) {
		glance(player);
		if (look < 8) {
			double yaw = Math.toRadians(look * 45.0D);
			Vec3 point = player.getEyePosition().add(-Math.sin(yaw) * 6.0D, -2.5D, Math.cos(yaw) * 6.0D);
			if (ServerLookController.turnToward(player, point) || ++ticks >= 12) {
				look++;
				ticks = 0;
			}
			return running();
		}
		phase = Phase.PICK;
		return running();
	}

	/** Every drop in view near the place, or near the last one picked up. */
	private void glance(ServerPlayer player) {
		AABB area = AABB.ofSize(place, 2.0D * ROUND, 2.0D * ROUND, 2.0D * ROUND);
		if (lastPick != null) area = area.minmax(AABB.ofSize(lastPick, 2.0D * TRAIL, 2.0D * TRAIL, 2.0D * TRAIL));
		for (ItemEntity item : player.level().getEntitiesOfClass(ItemEntity.class, area, one -> one.isAlive() && !one.getItem().isEmpty())) {
			// What the body itself threw away to make room is not theirs.
			if (item.getOwner() == player || !near(item.position()) || !ObservationVisibility.canSeeEntity(player, item)) continue;
			seen.put(item.getUUID(), item.position());
			ObservedDrops.remember(player, item);
		}
	}

	private boolean near(Vec3 at) {
		return at.distanceTo(place) <= ROUND || lastPick != null && at.distanceTo(lastPick) <= TRAIL;
	}

	private TickResult pick(ServerPlayer player, long now) {
		if (step == null) {
			glance(player);
			target = next(player);
			if (target == null) {
				account(player);
				// Things behind a tree or a rise only show from where the last one lay.
				if (!lookedAgain && lastPick != null) {
					lookedAgain = true;
					look = 0;
					phase = Phase.LOOK;
					return running();
				}
				return swept(player);
			}
			step = hands.pickUp(player, target, ids(errand.things));
		}
		Vec3 at = target.position();
		TickResult result = step.tick(player, now);
		if (result.state() == State.RUNNING) return running();
		dropStep(player);
		account(player);
		if (ServerFollowController.DANGER.contains(result.reasonCode())) return danger(player, result, "While picking up");
		if (result.state() == State.SUCCEEDED) {
			lastPick = at;
			return running();
		}
		refused.add(target.getUUID());
		if (result.reasonCode().equals("INVENTORY_FULL")) {
			bagFull = true;
			return swept(player);
		}
		return running();
	}

	/** The nearest thing seen and still lying there. */
	private ItemEntity next(ServerPlayer player) {
		ServerLevel level = (ServerLevel) player.level();
		ItemEntity best = null;
		for (UUID id : List.copyOf(seen.keySet())) {
			if (refused.contains(id)) continue;
			if (!(level.getEntity(id) instanceof ItemEntity item) || !item.isAlive()) {
				seen.remove(id);
				continue;
			}
			if (best == null || player.distanceToSqr(item) < player.distanceToSqr(best)) best = item;
		}
		// More things can lie there than the body's own memory of drops holds.
		if (best != null) ObservedDrops.remember(player, best);
		return best;
	}

	private TickResult swept(ServerPlayer player) {
		if (errand.things.isEmpty()) {
			ERRANDS.remove(player);
			return end(player, TickResult.failed("FETCH_NOTHING_THERE", String.format(Locale.ROOT, "%s within %.0f blocks of %.0f,%.0f,%.0f; dropped things vanish after five minutes with somebody near. Ask %s for the exact place",
					refused.isEmpty() ? "No things to be seen" : refused.size() + " things seen but none could be reached", ROUND, place.x, place.y, place.z, mateName), 0.5D));
		}
		errand.swept = true;
		phase = Phase.COME;
		return running();
	}

	private TickResult come(ServerPlayer player, long now) {
		if (step == null) step = hands.comeTo(Math.max(1L, deadline - now));
		TickResult result = step.tick(player, now);
		if (result.state() == State.RUNNING) return running();
		dropStep(player);
		if (result.state() != State.SUCCEEDED) {
			return end(player, new TickResult(result.state(), result.reasonCode(), result.message() + carrying() + "; the same order goes on", 0.8D, result.nextWaypoint()));
		}
		ServerPlayer mate = mate(player);
		if (mate == null) return running();
		if (thrownCount == 0) mateBag = contents(mate);
		ticks = 0;
		phase = Phase.THROW;
		return running();
	}

	private TickResult throwOne(ServerPlayer player) {
		ServerPlayer mate = mate(player);
		if (mate == null || player.distanceTo(mate) > ServerFollowController.GIVE_REACH + 0.5D || !player.hasLineOfSight(mate)) {
			input.release();
			phase = Phase.COME;
			return running();
		}
		stand(player, false);
		double flat = Math.hypot(mate.getX() - player.getX(), mate.getZ() - player.getZ());
		if (!ServerLookController.turnToward(player, flat < 2.0D ? mate.position() : mate.getEyePosition()) || ticks++ % THROW_TICKS != 0) return running();
		while (!errand.things.isEmpty()) {
			ItemStack owed = errand.things.getFirst();
			int slot = slotOf(player, owed);
			if (slot < 0) {
				// Eaten, worn or used on the way: nothing left of it to give.
				errand.things.removeFirst();
				continue;
			}
			int count = Math.min(owed.getCount(), player.getInventory().getItem(slot).getCount());
			String why = hands.drop(player, slot, count);
			if (why != null) return end(player, TickResult.failed("GIVE_REFUSED", why + carrying(), 0.9D));
			thrownCount += count;
			owed.shrink(count);
			if (owed.isEmpty()) errand.things.removeFirst();
			for (ItemEntity drop : player.level().getEntitiesOfClass(ItemEntity.class, player.getBoundingBox().inflate(3.0D), one -> one.getOwner() == player && one.getAge() <= 1)) {
				if (!thrown.contains(drop.getUUID())) thrown.add(drop.getUUID());
			}
			return running();
		}
		ticks = 0;
		phase = Phase.TAKE;
		return running();
	}

	/** Watches that the player takes them, and steps back from what would jump into its own bag again. */
	private TickResult take(ServerPlayer player) {
		ServerLevel level = (ServerLevel) player.level();
		int lying = 0;
		boolean tooNear = false;
		for (UUID id : thrown) {
			Entity entity = level.getEntity(id);
			if (!(entity instanceof ItemEntity drop) || !drop.isAlive()) continue;
			lying += drop.getItem().getCount();
			if (Math.hypot(drop.getX() - player.getX(), drop.getZ() - player.getZ()) < ServerFollowController.OWN_PICKUP && Math.abs(drop.getY() - player.getY()) < 2.0D) tooNear = true;
		}
		if (lying > 0 && ticks++ < TAKE_TICKS) {
			stand(player, tooNear);
			return running();
		}
		ServerPlayer mate = mate(player);
		List<ItemStack> took = mate == null ? List.of() : gained(mateBag, contents(mate));
		int count = Math.min(thrownCount, took.stream().mapToInt(ItemStack::getCount).sum());
		ERRANDS.remove(player);
		String left = refused.isEmpty() ? "" : "; " + refused.size() + (bagFull ? " or more things stayed there, your bag was full: the same order fetches the rest" : " things there could not be reached");
		if (thrownCount == 0) return end(player, TickResult.failed("FETCH_NOTHING_THERE", "Nothing of what was picked up is left to give" + left, 0.9D));
		if (lying == 0 && count >= thrownCount) return end(player, TickResult.succeeded(refused.isEmpty() ? "FETCHED" : "FETCHED_PARTLY", mateName + " has " + names(took) + left));
		return end(player, TickResult.succeeded("FETCHED_NOT_TAKEN", "Threw " + thrownCount + " things in front of " + mateName + "; they took " + count + ", " + lying + " still lie there" + left));
	}

	/** Books everything that came into the bag since the last look as the player's. */
	private void account(ServerPlayer player) {
		List<ItemStack> now = contents(player);
		for (ItemStack more : gained(bag, now)) add(errand.things, more, more.getCount());
		bag = now;
	}

	/** One entry a kind, with its full count. */
	private static List<ItemStack> contents(ServerPlayer player) {
		List<ItemStack> kinds = new ArrayList<>();
		for (int slot = 0; slot < player.getInventory().getContainerSize(); slot++) {
			ItemStack stack = player.getInventory().getItem(slot);
			if (!stack.isEmpty()) add(kinds, stack, stack.getCount());
		}
		return kinds;
	}

	static List<ItemStack> gained(List<ItemStack> before, List<ItemStack> after) {
		List<ItemStack> more = new ArrayList<>();
		for (ItemStack now : after) {
			int had = 0;
			for (ItemStack one : before) if (same(one, now)) had += one.getCount();
			if (now.getCount() > had) more.add(now.copyWithCount(now.getCount() - had));
		}
		return more;
	}

	private static void add(List<ItemStack> kinds, ItemStack stack, int count) {
		for (ItemStack kind : kinds) {
			if (!same(kind, stack)) continue;
			kind.grow(count);
			return;
		}
		kinds.add(stack.copyWithCount(count));
	}

	/** The same thing even if it was used since: a sword drawn on the way back is still theirs. */
	static boolean same(ItemStack a, ItemStack b) {
		if (!ItemStack.isSameItem(a, b)) return false;
		if (ItemStack.isSameItemSameComponents(a, b)) return true;
		if (!a.isDamageableItem()) return false;
		ItemStack one = a.copyWithCount(1), other = b.copyWithCount(1);
		one.remove(DataComponents.DAMAGE);
		other.remove(DataComponents.DAMAGE);
		return ItemStack.isSameItemSameComponents(one, other);
	}

	/** Backpack and hotbar; the very same wear first, so two swords of one kind are not mixed up. */
	private static int slotOf(ServerPlayer player, ItemStack owed) {
		int alike = -1;
		for (int slot = 35; slot >= 0; slot--) {
			ItemStack stack = player.getInventory().getItem(slot);
			if (stack.isEmpty() || !same(stack, owed)) continue;
			if (ItemStack.isSameItemSameComponents(stack, owed)) return slot;
			alike = slot;
		}
		return alike;
	}

	private ServerPlayer mate(ServerPlayer player) {
		ServerPlayer mate = ((ServerLevel) player.level()).getServer().getPlayerList().getPlayer(mateId);
		return mate == null || !mate.isAlive() || mate.level() != player.level() ? null : mate;
	}

	private static String id(ItemStack stack) {
		return BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
	}

	private static Set<String> ids(List<ItemStack> things) {
		Set<String> ids = new HashSet<>();
		for (ItemStack thing : things) ids.add(id(thing));
		return ids;
	}

	private static String names(List<ItemStack> things) {
		StringBuilder text = new StringBuilder();
		for (int i = 0; i < Math.min(NAMED, things.size()); i++) {
			if (i > 0) text.append(", ");
			text.append(things.get(i).getCount()).append("x ").append(id(things.get(i)));
		}
		if (things.size() > NAMED) text.append(" and ").append(things.size() - NAMED).append(" more kinds");
		return text.toString();
	}

	private String carrying() {
		return errand == null || errand.things.isEmpty() ? "" : "; you carry for " + mateName + ": " + names(errand.things);
	}

	private String where() {
		return switch (phase) {
			case GO -> "on the way there";
			case LOOK, PICK -> "while picking up";
			case COME, THROW, TAKE -> "on the way back to " + mateName;
		};
	}

	private TickResult danger(ServerPlayer player, TickResult result, String when) {
		return end(player, TickResult.failed(result.reasonCode(), when + ": " + result.message() + carrying() + "; the same order goes on", 0.5D));
	}

	private TickResult running() {
		return TickResult.running(switch (phase) {
			case GO -> 0.1D;
			case LOOK, PICK -> 0.5D;
			case COME -> 0.7D;
			case THROW, TAKE -> 0.9D;
		});
	}

	private void stand(ServerPlayer player, boolean back) {
		input.apply(player, new AgentInputState(back ? -1.0F : 0.0F, 0.0F, false, back, false, false, false,
				player.getYRot(), Mth.clamp(player.getXRot(), -90.0F, 90.0F), player.getInventory().getSelectedSlot(), InteractionHand.MAIN_HAND));
	}

	private void dropStep(ServerPlayer player) {
		if (step != null) step.cancel(player);
		step = null;
	}

	private TickResult end(ServerPlayer player, TickResult result) {
		cancel(player);
		return result;
	}

	@Override
	public void cancel(ServerPlayer player) {
		dropStep(player);
		input.release();
		// Stopped with a thing just taken: it is still the player's.
		if (errand != null && (phase == Phase.LOOK || phase == Phase.PICK) && player.isAlive()) account(player);
	}

	@Override
	public void resumed(ServerPlayer player) {
		if (step != null) step.resumed(player);
	}
}
