package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.server.WorldMemory;
import dev.agaminggod.mineagen.server.perception.ObservationVisibility;
import dev.agaminggod.mineagen.server.perception.SightedFeatures;
import dev.agaminggod.mineagen.server.runtime.AdvancedInteractionService;
import dev.agaminggod.mineagen.server.runtime.HotbarSwapTarget;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.EntityReference;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.OwnableEntity;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.animal.equine.AbstractHorse;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * What the animal order's jobs share: which animals were seen, whose they are, and one right click on one of them.
 * An animal with a name, a lead, somebody's collar or saddle, a fence or built walls round it or a built roof over it is
 * a person's and is left alone,
 * unless the order says that person agreed.
 */
abstract class ServerAnimalController extends ServerChoreController {
	protected static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger("Mineagen/animals");
	static final double CLICK_FROM = 2.0D;
	private static final int MOST_WALKS = 8, MOST_LOOKS = 2, MOST_REFUSED = 5;
	/** A horse is thrown off about ten times before it is tame; this many is bad luck beyond reason. */
	private static final int MOST_MOUNTS = 60;

	/** RUNNING: on the way or turning. DONE: the game took the click. GONE: given up, with the reason among the skipped. */
	enum Click { RUNNING, DONE, GONE }

	private static final Map<UUID, Set<UUID>> OWN = WorldMemory.perWorld(new java.util.concurrent.ConcurrentHashMap<>());

	protected final AnimalJobs.Order order;
	/** Where each animal this job could use was last seen. */
	protected final Map<UUID, Vec3> seen = new LinkedHashMap<>();
	protected final Set<UUID> done = new HashSet<>();
	protected UUID target;
	private final Map<UUID, Integer> refusals = new HashMap<>(), looks = new HashMap<>(), mounts = new HashMap<>();
	protected String shortCode, shortWhy;

	ServerAnimalController(AnimalJobs.Order order, BlockPos around, long now, FarmJobs.Hands hands) {
		super(around, order.radius(), order.timeoutMs(), now, hands);
		this.order = order;
		LOGGER.info("ANIMAL {} {} count={} to={}", order.job().wireName(), order.only() == null ? order.type() : order.only(), order.count(), order.to());
	}

	/** Whether this job has something to do with the animal, by what a player sees on it. */
	abstract boolean wanted(ServerPlayer player, Mob animal);

	@Override
	final String timeoutCode() {
		return "ANIMAL_TIMEOUT";
	}

	@Override
	void scan(ServerPlayer player) {
		for (Mob animal : player.level().getEntitiesOfClass(Mob.class, new AABB(center).inflate(radius), Mob::isAlive)) {
			if (named(animal) && wanted(player, animal) && ObservationVisibility.canSeeEntity(player, animal)) seen.put(animal.getUUID(), animal.position());
		}
	}

	private boolean named(Mob animal) {
		return order.only() != null ? order.only().equals(animal.getUUID()) : order.type() == null || order.type().equals(id(animal));
	}

	protected static String id(Entity entity) {
		return BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString();
	}

	/** Its short name, or the one a player gave it. */
	protected static String called(Entity entity) {
		return entity.hasCustomName() ? "\"" + entity.getCustomName().getString() + "\"" : id(entity).replace("minecraft:", "");
	}

	/** The nearest seen animal still to do that is nobody else's; a person's is skipped with the reason. */
	protected final Mob pick(ServerPlayer player, Comparator<Mob> better) {
		while (true) {
			Mob best = null;
			for (UUID id : Set.copyOf(seen.keySet())) {
				if (done.contains(id) || skipped.containsKey(id)) continue;
				Mob animal = find(player, id);
				if (animal == null || !wanted(player, animal)) {
					seen.remove(id);
					continue;
				}
				if (best == null || better.compare(animal, best) < 0) best = animal;
			}
			if (best == null) return null;
			String whose = order.allowed() ? null : somebodys(player, best);
			if (whose == null) return best;
			skip(best.getUUID(), called(best) + " " + best.getUUID() + " at " + cell(best.blockPosition()) + " " + whose);
			shortOf("ANIMAL_BELONGS", "the " + called(best) + " at " + cell(best.blockPosition()) + " " + whose
					+ ", so it is somebody's; ask them, and order it again with allowed:true once they say yes");
		}
	}

	protected final Comparator<Mob> nearest(ServerPlayer player) {
		return Comparator.comparingDouble(animal -> seen.get(animal.getUUID()).distanceToSqr(player.position()));
	}

	/** An animal seen before that is still there; its place stays as last seen until it is in sight again. */
	protected final Mob find(ServerPlayer player, UUID id) {
		if (!(player.level().getEntity(id) instanceof Mob animal) || !animal.isAlive()) return null;
		if (animal == player.getVehicle() || ObservationVisibility.canSeeEntity(player, animal)) seen.put(id, animal.position());
		return seen.containsKey(id) ? animal : null;
	}

	/** Why a player would take the animal for somebody's; null when it is wild or the bot's own. */
	static String somebodys(ServerPlayer player, Mob animal) {
		if (mine(player, animal)) return null;
		UUID owner = owner(animal);
		if (owner != null) return "is tamed by somebody else";
		if (animal.hasCustomName()) return "has a name";
		if (animal.isLeashed()) return "is on a lead";
		if (animal.isSaddled()) return "wears a saddle";
		if (animal.isVehicle()) return "has a rider";
		if (AnimalPlan.penned(animal.blockPosition(), at -> ground(player, at))) return "is fenced or walled in";
		return AnimalPlan.roofed(animal.blockPosition(), at -> ground(player, at)) ? "stands under a built roof" : null;
	}

	/** The bot's own: tamed by it, on its lead, or one it saddled or tied up before. */
	static boolean mine(ServerPlayer player, Mob animal) {
		return player.getUUID().equals(owner(animal)) || animal.isLeashed() && animal.getLeashHolder() == player
				|| OWN.getOrDefault(player.getUUID(), Set.of()).contains(animal.getUUID());
	}

	/** Remembers an animal nothing in the game marks as the bot's; one a person lent stays that person's. */
	protected final void own(ServerPlayer player, Mob animal) {
		if (order.allowed() && !mine(player, animal)) return;
		OWN.computeIfAbsent(player.getUUID(), id -> java.util.concurrent.ConcurrentHashMap.newKeySet()).add(animal.getUUID());
	}

	protected static UUID owner(Mob animal) {
		if (!(animal instanceof OwnableEntity owned)) return null;
		EntityReference<LivingEntity> owner = owned.getOwnerReference();
		return owner == null ? null : owner.getUUID();
	}

	protected static boolean tame(Mob animal) {
		return animal instanceof TamableAnimal pet ? pet.isTame() : animal instanceof AbstractHorse horse && horse.isTamed();
	}

	protected static AnimalPlan.Ground ground(ServerPlayer player, BlockPos at) {
		return ground(player.level(), at, known(player, at));
	}

	protected static AnimalPlan.Ground ground(BlockGetter level, BlockPos at, BlockState state) {
		if (state == null) return AnimalPlan.Ground.UNKNOWN;
		if (fence(state)) return AnimalPlan.Ground.FENCE;
		if (state.getCollisionShape(level, at).isEmpty()) return AnimalPlan.Ground.OPEN;
		return SightedFeatures.built(state, null) ? AnimalPlan.Ground.BUILT : AnimalPlan.Ground.SOLID;
	}

	/** A fence, a wall or a gate, open or shut: a pen with its gate left open is still somebody's. */
	protected static boolean fence(BlockState state) {
		String id = blockId(state);
		return id.endsWith("_fence") || id.endsWith("_fence_gate") || id.endsWith("_wall");
	}

	/** Walks up, turns and right-clicks once with the item, or with an empty hand when {@code with} is null. */
	protected final Click click(ServerPlayer player, Mob animal, Predicate<ItemStack> with, long now) {
		UUID id = animal.getUUID();
		Vec3 last = seen.get(id);
		if (last == null) return give(animal, "went out of sight");
		// Walked for twice without getting there.
		if (skipped.containsKey(id)) return Click.GONE;
		boolean sight = ObservationVisibility.canSeeEntity(player, animal);
		if (!sight && player.position().distanceTo(last) <= CLICK_FROM + 0.8D && !ServerLookController.turnToward(player, last.add(0.0D, 0.7D, 0.0D))) return Click.RUNNING;
		sight = ObservationVisibility.canSeeEntity(player, animal);
		Vec3 aim = sight ? ServerHerdController.clearAim(player, animal) : null;
		if (aim == null) {
			int tries = walksFor(id);
			if (tries >= MOST_WALKS) return give(animal, "could not get to it");
			if (player.position().distanceTo(last) > CLICK_FROM + 0.8D) {
				walkTo(player, id, last, tries % 2 == 0 ? CLICK_FROM : CLICK_FROM + 0.8D, now);
			} else if (!sight) {
				if (looks.merge(id, 1, Integer::sum) > MOST_LOOKS) return give(animal, "went out of sight");
				lookRound(player);
			} else {
				Vec3 side = ServerHerdController.besideAnimal(player, last, tries);
				walkTo(player, id, side == null ? last : side, side == null ? 1.0D : 0.4D, now);
			}
			return Click.RUNNING;
		}
		if (with == null ? !emptyHand(player) : !hold(player, with)) return give(animal, with == null ? "no slot free for an empty hand" : "nothing to use on it in hand");
		if (!readyToClick(player, aim)) return Click.RUNNING;
		String refused = null;
		try {
			hands.useEntity(player, animal, aim);
		} catch (AgentDomainException no) {
			refused = no.code();
		}
		clicked(player, refused == null);
		if (refused == null) {
			reached(id);
			return Click.DONE;
		}
		return refusals.merge(id, 1, Integer::sum) < MOST_REFUSED ? Click.RUNNING : give(animal, "refused the click (" + refused + ")");
	}

	/**
	 * Sits down on an untamed horse again and again until it stops throwing its rider off. DONE once it is tame; the body
	 * may still sit on it.
	 */
	protected final Click breakIn(ServerPlayer player, AbstractHorse horse, long now) {
		if (horse.isTamed()) return Click.DONE;
		if (player.getVehicle() == horse) return Click.RUNNING;
		if (mounts.getOrDefault(horse.getUUID(), 0) >= MOST_MOUNTS) return give(horse, "threw the rider off " + MOST_MOUNTS + " times");
		Click click = click(player, horse, null, now);
		if (click != Click.DONE) return click;
		if (player.getVehicle() == horse) mounts.merge(horse.getUUID(), 1, Integer::sum);
		else if (refusals.merge(horse.getUUID(), 1, Integer::sum) >= MOST_REFUSED) return give(horse, "did not let the body on");
		return Click.RUNNING;
	}

	protected final int mountsOf(Mob animal) {
		return mounts.getOrDefault(animal.getUUID(), 0);
	}

	/** Selects an empty hotbar slot, making one from an empty pack slot when there is none. */
	protected static boolean emptyHand(ServerPlayer player) {
		Inventory inventory = player.getInventory();
		if (player.getMainHandItem().isEmpty()) return true;
		for (int slot = 0; slot < 9; slot++) {
			if (!inventory.getItem(slot).isEmpty()) continue;
			inventory.setSelectedSlot(slot);
			return true;
		}
		for (int slot = 9; slot < 36; slot++) {
			if (!inventory.getItem(slot).isEmpty()) continue;
			if (player.containerMenu != player.inventoryMenu) player.closeContainer();
			int hotbar = HotbarSwapTarget.spare(inventory);
			if (AdvancedInteractionService.swapIntoHotbar(player, slot, hotbar) != null) return false;
			inventory.setSelectedSlot(hotbar);
			return player.getMainHandItem().isEmpty();
		}
		return false;
	}

	/** This animal is out, with the reason. */
	protected final Click give(Mob animal, String why) {
		skip(animal.getUUID(), called(animal) + " " + animal.getUUID() + ": " + why);
		return Click.GONE;
	}

	/** Why the order cannot do more; the last reason counts. */
	protected final TickResult shortOf(String code, String why) {
		shortCode = code;
		shortWhy = why;
		return null;
	}

	/** Nothing of the kind left: says so, unless what was seen belongs to somebody. */
	protected final TickResult noneLeft(String what) {
		if (!"ANIMAL_BELONGS".equals(shortCode)) shortOf("NO_ANIMALS", (seen.isEmpty() ? "no " : "no more ") + what + " seen within " + radius + " blocks of " + cell(center));
		return null;
	}

	protected final String name() {
		return order.type() == null ? "animal" : order.type().replace("minecraft:", "");
	}

	/** A horse not yet tame and saddled is no seat to be left on: the next walk, dig or flight would be refused. */
	@Override
	public void cancel(ServerPlayer player) {
		if (player.getVehicle() instanceof AbstractHorse horse && (!horse.isSaddled() || order.job() == AnimalPlan.Job.TAME)) player.stopRiding();
		super.cancel(player);
	}

	@Override
	boolean wantsMore(ServerPlayer player) {
		return "NO_ANIMALS".equals(shortCode);
	}
}
