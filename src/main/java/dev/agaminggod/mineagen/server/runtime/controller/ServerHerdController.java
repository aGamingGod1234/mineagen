package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.server.perception.ObservationVisibility;
import dev.agaminggod.mineagen.server.runtime.InventoryRoom;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/** farm jobs breed, shear and milk: walks up to seen grown animals and right-clicks each with the food, shears or bucket. */
public final class ServerHerdController extends ServerChoreController {
	/** Vanilla partners find each other within 8 blocks. */
	private static final double PARTNER_WITHIN = 8.0D;
	private static final double CLICK_FROM = 2.0D;
	private static final int MOST_WALKS = 6, MOST_CLICKS = 4, MOST_LOOKS = 2, MOST_LEADS = 3;
	/** Parts of an animal's box to aim at, its middle first. */
	private static final double[] AIM_PARTS = { 0.5D, 0.75D, 0.25D, 0.95D, 0.05D };
	/** Two fed animals walk together and need three seconds of courting. */
	private static final long BIRTH_WAIT_MS = 12_000L;
	private static final Set<String> TOO_GOOD_TO_FEED = Set.of("minecraft:golden_carrot", "minecraft:golden_apple", "minecraft:enchanted_golden_apple");

	private final FarmPlan.Job job;
	private final int asked;
	private String type;
	/** A grown animal as last seen; {@code ready}: no hearts yet, or wool on. */
	private record Seen(String type, Vec3 at, boolean ready) { }

	private final Map<UUID, Seen> grown = new LinkedHashMap<>();
	private final Set<UUID> young = new HashSet<>();
	/** Young ones first seen once a pair was fed, near a fed animal: any other was there before. */
	private final Set<UUID> newborn = new HashSet<>();
	private final Set<UUID> done = new HashSet<>();
	private final Map<UUID, Integer> clicks = new HashMap<>();
	private UUID target, partner;
	private int pairs, fed, handled;
	private long bornBy;
	/** Where the last fed animal stood: only one near it can be its partner. */
	private Vec3 fedAt;
	private final List<Vec3> fedPlaces = new ArrayList<>();
	private final Map<UUID, Integer> looks = new HashMap<>();
	/** Where an animal following the food is led to, and how often that was done. */
	private Vec3 leadTo;
	private boolean leadLook;
	private int leads;
	private String shortCode, shortWhy;

	public ServerHerdController(FarmPlan.Job job, String what, Integer count, BlockPos at, int radius, long timeoutMs, long now, FarmJobs.Hands hands) {
		super(at, radius, timeoutMs, now, hands);
		this.job = job;
		this.type = job == FarmPlan.Job.SHEAR ? "minecraft:sheep" : FarmPlan.animal(what);
		// One cow fills every bucket, so a bare "milk" means one; breeding and shearing go through the herd.
		this.asked = count != null ? count : job == FarmPlan.Job.MILK ? 1 : 0;
	}

	@Override
	void scan(ServerPlayer player) {
		// Two parents near the edge can meet past it, so young ones are counted a little further out, before and after.
		AABB herd = new AABB(center).inflate(radius);
		for (Animal animal : player.level().getEntitiesOfClass(Animal.class, herd.inflate(PARTNER_WITHIN), Animal::isAlive)) {
			if (!wanted(animal) || !ObservationVisibility.canSeeEntity(player, animal)) continue;
			if (animal.isBaby()) {
				if (young.add(animal.getUUID()) && pairs > 0 && fedPlaces.stream().anyMatch(at -> at.distanceTo(animal.position()) <= PARTNER_WITHIN)) newborn.add(animal.getUUID());
			}
			else if (herd.intersects(animal.getBoundingBox())) see(animal);
		}
	}

	private void see(Animal animal) {
		boolean ready = switch (job) {
			case BREED -> !animal.isInLove();
			case SHEAR -> animal instanceof Sheep sheep && !sheep.isSheared();
			default -> true;
		};
		grown.put(animal.getUUID(), new Seen(id(animal), animal.position(), ready));
	}

	private boolean wanted(Animal animal) {
		String id = id(animal);
		if (type != null) return type.equals(id);
		return job == FarmPlan.Job.MILK ? FarmPlan.knows(job, id) : FarmPlan.BREED_FOOD.containsKey(id);
	}

	private static String id(Entity entity) {
		return BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString();
	}

	@Override
	TickResult next(ServerPlayer player, long now) {
		return switch (job) {
			case BREED -> breed(player, now);
			case SHEAR -> shear(player, now);
			default -> milk(player, now);
		};
	}

	private TickResult breed(ServerPlayer player, long now) {
		if (type == null) type = mostWithFood(player);
		if (type == null) return shortOf("NO_ANIMALS", "no two grown farm animals of one kind seen that anything carried feeds");
		if (target == null) {
			if (asked > 0 && pairs >= asked) return awaitBirth(player, now);
			if (leadLook && leadTo == null) {
				leadLook = false;
				lookRound(player);
				return running();
			}
			List<UUID> free = free(player);
			UUID first = null, second = null;
			for (UUID one : free) {
				Vec3 at = grown.get(one).at();
				second = free.stream().filter(other -> !other.equals(one) && grown.get(other).at().distanceTo(at) <= PARTNER_WITHIN)
						.min(Comparator.comparingDouble(other -> grown.get(other).at().distanceToSqr(at))).orElse(null);
				if (second != null) {
					first = one;
					break;
				}
			}
			if (first == null) {
				if (free.size() >= 2 && find(player, free.getFirst()) instanceof Animal hungry && carried(player, food(hungry)) < 2) {
					shortOf("NO_FOOD", "fewer than two of what " + name() + " eat (" + FarmPlan.BREED_FOOD.getOrDefault(type, "their food") + ")");
					return awaitBirth(player, now);
				}
				TickResult led = lead(player, free, now);
				if (led != null) return led;
				shortOf("NO_ANIMALS", grown.isEmpty() ? "no grown " + name() + " seen within " + radius + " blocks"
						: "no two grown " + name() + " ready near each other (" + grown.size() + " seen; after a baby they rest 5 minutes)");
				return awaitBirth(player, now);
			}
			Animal kind = find(player, first);
			if (kind == null) {
				grown.remove(first);
				return running();
			}
			if (carried(player, food(kind)) < 2) {
				shortOf("NO_FOOD", "fewer than two of what " + name() + " eat (" + FarmPlan.BREED_FOOD.getOrDefault(type, "their food") + ")");
				return awaitBirth(player, now);
			}
			leadTo = null;
			target = first;
			partner = second;
		}
		Animal animal = find(player, target);
		if (animal == null) return lost();
		return click(player, animal, food(animal), now, animal::isInLove, () -> {
			fed++;
			bornBy = now + BIRTH_WAIT_MS;
			fedAt = animal.position();
			fedPlaces.add(fedAt);
			if (partner == null) pairs++;
			target = partner;
			partner = null;
		});
	}

	/** After the last pair the babies are counted; they come within seconds. */
	private TickResult awaitBirth(ServerPlayer player, long now) {
		if (now >= bornBy || newborn.size() >= pairs) return null;
		if (player.tickCount % 10 == 0) scan(player);
		grown.values().stream().map(Seen::at).min(Comparator.comparingDouble(at -> at.distanceToSqr(player.position())))
				.ifPresent(at -> ServerLookController.turnToward(player, at.add(0.0D, 0.7D, 0.0D)));
		return running();
	}

	/** The kind with the most grown animals seen that some carried food feeds. */
	private String mostWithFood(ServerPlayer player) {
		return free(player).stream().filter(id -> find(player, id) instanceof Animal animal && slotOf(player, food(animal)) >= 0)
				.collect(Collectors.groupingBy(id -> grown.get(id).type(), Collectors.counting()))
				.entrySet().stream().filter(row -> row.getValue() >= 2).max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
	}

	private static Predicate<ItemStack> food(Animal animal) {
		return stack -> !stack.isEmpty() && animal.isFood(stack) && !TOO_GOOD_TO_FEED.contains(itemId(stack));
	}

	private TickResult shear(ServerPlayer player, long now) {
		if (target == null) {
			if (asked > 0 && handled >= asked) return null;
			// Each sheep's wool before the next sheep: it lies where that one stood.
			if (collectDrops(player, now)) return running();
			List<UUID> woolly = free(player);
			if (woolly.isEmpty()) return shortOf("NO_ANIMALS", grown.isEmpty() ? "no grown sheep seen within " + radius + " blocks" : "no more sheep with wool seen");
			if (slotOf(player, stack -> stack.is(Items.SHEARS)) < 0) return shortOf("NO_SHEARS", "no shears (2 iron ingots)");
			target = woolly.getFirst();
		}
		Animal animal = find(player, target);
		if (!(animal instanceof Sheep sheep)) return lost();
		Set<UUID> before = itemsNear(player, sheep.blockPosition()).stream().map(Entity::getUUID).collect(Collectors.toSet());
		return click(player, sheep, stack -> stack.is(Items.SHEARS), now, sheep::isSheared, () -> {
			handled++;
			witness(player, sheep.blockPosition(), before);
			target = null;
		});
	}

	private TickResult milk(ServerPlayer player, long now) {
		if (handled >= asked) return null;
		if (target == null) {
			List<UUID> cows = free(player);
			if (cows.isEmpty()) return shortOf("NO_ANIMALS", "no grown " + (type == null ? "cow or goat" : name()) + " seen within " + radius + " blocks");
			target = cows.getFirst();
		}
		if (slotOf(player, stack -> stack.is(Items.BUCKET)) < 0) return shortOf("NO_BUCKET", "no empty bucket (3 iron ingots)");
		if (!InventoryRoom.canTake(player, new ItemStack(Items.MILK_BUCKET))) return shortOf("INVENTORY_FULL", "no room for a milk bucket");
		Animal animal = find(player, target);
		if (animal == null) return lost();
		int before = carried(player, stack -> stack.is(Items.MILK_BUCKET));
		return click(player, animal, stack -> stack.is(Items.BUCKET), now, () -> carried(player, stack -> stack.is(Items.MILK_BUCKET)) > before, () -> {
			handled++;
			clicks.remove(target);
			reached(target);
		});
	}

	/** Seen grown animals still to do, nearest first by where each was last seen. */
	private List<UUID> free(ServerPlayer player) {
		List<UUID> rows = new ArrayList<>();
		for (UUID id : List.copyOf(grown.keySet()))
			if (!done.contains(id) && !skipped.containsKey(id) && find(player, id) != null && grown.get(id).ready()) rows.add(id);
		rows.sort(Comparator.comparingDouble(id -> grown.get(id).at().distanceToSqr(player.position())));
		return rows;
	}

	/** A seen animal that is still there; its place and state stay as last seen until it is in sight again. */
	private Animal find(ServerPlayer player, UUID id) {
		if (!(player.level().getEntity(id) instanceof Animal animal) || !animal.isAlive()) return null;
		if (ObservationVisibility.canSeeEntity(player, animal)) see(animal);
		return grown.containsKey(id) ? animal : null;
	}

	/** Walks up, turns and right-clicks; {@code took} tells whether it worked, {@code then} counts it. */
	private TickResult click(ServerPlayer player, Animal animal, Predicate<ItemStack> with, long now, java.util.function.BooleanSupplier took, Runnable then) {
		UUID id = animal.getUUID();
		Vec3 last = grown.get(id).at();
		boolean seen = ObservationVisibility.canSeeEntity(player, animal);
		if (!seen && player.position().distanceTo(last) <= CLICK_FROM + 0.8D && !ServerLookController.turnToward(player, last.add(0.0D, 0.7D, 0.0D))) return running();
		seen = ObservationVisibility.canSeeEntity(player, animal);
		Vec3 aim = seen ? clearAim(player, animal) : null;
		if (aim == null) {
			// No way to it, twice: the next one.
			if (skipped.containsKey(id)) return lost();
			int tries = walksFor(id);
			if (tries >= MOST_WALKS) return give(id, "could not get to it");
			if (player.position().distanceTo(last) > CLICK_FROM + 0.8D) return walkTo(player, id, last, tries % 2 == 0 ? CLICK_FROM : CLICK_FROM + 0.8D, now);
			if (!seen) {
				// It walked off unseen: a look round finds it, else it is only an animal seen earlier.
				if (looks.merge(id, 1, Integer::sum) > MOST_LOOKS) return lost();
				lookRound(player);
				return running();
			}
			// Another animal or a plant stands before it: from its other sides.
			Vec3 side = besideAnimal(player, last, tries);
			return walkTo(player, id, side == null ? last : side, side == null ? 1.0D : 0.4D, now);
		}
		if (!grown.get(id).ready()) return give(id, job == FarmPlan.Job.BREED ? "in love already" : "no wool on it");
		if (!hold(player, with)) return give(id, "nothing to use on it in hand");
		if (!readyToClick(player, aim)) return running();
		String refused = null;
		try {
			hands.useEntity(player, animal, aim);
		} catch (AgentDomainException no) {
			refused = no.code();
		}
		boolean worked = refused == null && took.getAsBoolean();
		clicked(player, worked);
		if (worked) {
			done.add(id);
			if (job == FarmPlan.Job.MILK) done.remove(id);
			then.run();
			return running();
		}
		// Moved out of the crosshair between the look and the click: again; a plain no means it is not ready.
		if (("TARGET_OBSTRUCTED".equals(refused) || "TARGET_TOO_FAR".equals(refused) || "TARGET_NOT_VISIBLE".equals(refused))
				&& clicks.merge(id, 1, Integer::sum) < MOST_CLICKS) return running();
		return give(id, "INTERACTION_REJECTED".equals(refused) || refused == null ? job == FarmPlan.Job.BREED ? "not ready to breed yet" : "it gave nothing" : refused);
	}

	/** A point of the animal the crosshair meets before any block, plant or other animal; null when all of it is hidden or too far. */
	static Vec3 clearAim(ServerPlayer player, net.minecraft.world.entity.Entity animal) {
		Vec3 eye = player.getEyePosition();
		double reach = player.entityInteractionRange() - 0.2D;
		AABB box = animal.getBoundingBox();
		if (box.distanceToSqr(eye) > reach * reach) return null;
		List<AABB> others = player.level().getEntities(player, player.getBoundingBox().inflate(reach), other -> other != animal && other.isPickable())
				.stream().map(other -> other.getBoundingBox().inflate(other.getPickRadius())).toList();
		for (double up : AIM_PARTS) for (double x : AIM_PARTS) for (double z : AIM_PARTS) {
			Vec3 at = new Vec3(box.minX + x * box.getXsize(), box.minY + up * box.getYsize(), box.minZ + z * box.getZsize());
			Vec3 meets = box.clip(eye, at).orElse(at);
			if (eye.distanceTo(meets) > reach || others.stream().anyMatch(other -> other.contains(eye) || other.clip(eye, meets).isPresent())) continue;
			var block = player.level().clip(new ClipContext(eye, meets, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
			if (block.getType() == HitResult.Type.MISS) return at;
		}
		return null;
	}

	/** Seen ground two blocks from the animal, another side with each try; null when none is seen. */
	static Vec3 besideAnimal(ServerPlayer player, Vec3 animal, int tries) {
		List<Vec3> sides = new ArrayList<>();
		BlockPos at = BlockPos.containing(animal);
		for (int dx = -2; dx <= 2; dx++) for (int dz = -2; dz <= 2; dz++) for (int dy = 1; dy >= -1; dy--) {
			if (Math.max(Math.abs(dx), Math.abs(dz)) == 2 && Math.abs(dx) + Math.abs(dz) < 4 && stands(player, at.offset(dx, dy, dz))) sides.add(Vec3.atBottomCenterOf(at.offset(dx, dy, dz)));
		}
		sides.removeIf(side -> side.distanceTo(player.position()) < 1.0D);
		sides.sort(Comparator.comparingDouble(side -> side.distanceToSqr(player.position())));
		return sides.isEmpty() ? null : sides.get(Math.min(tries * 2, sides.size() - 1));
	}

	/**
	 * Two grown ones too far apart to find each other: goes to the one with the food in hand, which animals follow, then to
	 * the other. Null when there are no two, or it was tried often enough.
	 */
	private TickResult lead(ServerPlayer player, List<UUID> free, long now) {
		if (leadTo != null) {
			// From the first animal the ground to the other is in view: a fence on it ends the leading.
			Vec3 to = leadTo;
			if (!ServerLookController.turnToward(player, to.add(0.0D, 0.7D, 0.0D))) return running();
			leadTo = null;
			if (fenced(player, player.position(), to)) {
				leads = MOST_LEADS;
				return null;
			}
			leadLook = true;
			return walkTo(player, "lead " + leads + " on", to, CLICK_FROM, now);
		}
		if (free.size() < 2 || leads >= MOST_LEADS) return null;
		UUID one = null, other = null;
		for (UUID a : free) for (UUID b : free) {
			if (!a.equals(b) && (one == null || grown.get(a).at().distanceToSqr(grown.get(b).at()) < grown.get(one).at().distanceToSqr(grown.get(other).at()))) {
				one = a;
				other = b;
			}
		}
		if (fenced(player, grown.get(one).at(), grown.get(other).at())) return null;
		if (!(find(player, one) instanceof Animal kind) || carried(player, food(kind)) < 2 || !hold(player, food(kind))) return null;
		leads++;
		leadTo = grown.get(other).at();
		return walkTo(player, "lead " + leads, grown.get(one).at(), CLICK_FROM, now);
	}

	/** Whether a seen fence, wall or gate stands between: nothing is led in or out of a pen. */
	static boolean fenced(ServerPlayer player, Vec3 from, Vec3 to) {
		int steps = (int) Math.ceil(from.distanceTo(to) * 2.0D);
		for (int step = 0; step <= steps; step++) for (int up = 0; up <= 1; up++) {
			var state = known(player, BlockPos.containing(from.lerp(to, step / (double) Math.max(1, steps)).add(0.0D, up, 0.0D)));
			if (state != null && List.of("_fence", "_fence_gate", "_wall").stream().anyMatch(blockId(state)::endsWith)) return true;
		}
		return false;
	}

	private TickResult give(UUID id, String why) {
		skip(id, name() + " " + id + ": " + why);
		return lost();
	}

	/** This animal is out; a fed one keeps its hearts for 30 seconds, so another partner is looked for. */
	private TickResult lost() {
		if (target != null) grown.remove(target);
		target = null;
		if (job == FarmPlan.Job.BREED && fed > pairs * 2) return repair();
		partner = null;
		return running();
	}

	private TickResult repair() {
		partner = null;
		target = grown.keySet().stream().filter(id -> !done.contains(id) && !skipped.containsKey(id) && grown.get(id).ready() && fedAt != null
						&& grown.get(id).at().distanceTo(fedAt) <= PARTNER_WITHIN)
				.min(Comparator.comparingDouble(id -> grown.get(id).at().distanceToSqr(fedAt))).orElse(null);
		if (target == null) fed--;
		return running();
	}

	private TickResult shortOf(String code, String why) {
		shortCode = code;
		shortWhy = why;
		return null;
	}

	private String name() {
		return type == null ? "animals" : type.replace("minecraft:", "");
	}

	@Override
	TickResult finish(ServerPlayer player, long now) {
		int got = job == FarmPlan.Job.BREED ? pairs : handled;
		String text = facts(player) + String.format(Locale.ROOT, " in %.0f s", seconds(now)) + leftAlone();
		if (shortWhy == null) shortOf("NO_ANIMALS", "no more " + name() + " to go to");
		if (got == 0) return TickResult.failed(shortCode, shortWhy + leftAlone(), 0.0D);
		if (asked > got) return TickResult.failed(shortCode, "Only " + got + " of " + asked + ": " + shortWhy + "; " + text, progress());
		if (job == FarmPlan.Job.BREED && newborn.size() < pairs) return TickResult.failed("NO_BABIES", "Fewer babies seen than pairs fed, maybe a fence between two; " + text, progress());
		return TickResult.succeeded("FARM_TENDED", text);
	}

	@Override
	String facts(ServerPlayer player) {
		if (job == FarmPlan.Job.BREED) return pairs == 0 ? "" : "fed " + pairs + " pair(s) of " + name() + ", " + newborn.size() + " babies seen born"
				+ " (they grow up in about 20 minutes; the parents can breed again in 5)";
		return handled == 0 ? "" : job == FarmPlan.Job.SHEAR ? "sheared " + handled + " sheep (wool grows back once they eat grass)" : "filled " + handled + " milk bucket(s)";
	}

	@Override
	boolean wantsMore(ServerPlayer player) {
		int got = job == FarmPlan.Job.BREED ? pairs : handled;
		return "NO_ANIMALS".equals(shortCode) && (asked > got || got == 0);
	}

	@Override
	double progress() {
		int got = job == FarmPlan.Job.BREED ? pairs : handled;
		return asked <= 0 ? 0.0D : Math.min(0.99D, got / (double) asked);
	}
}
