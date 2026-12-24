package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.OfflineAgentPlayers;
import dev.agaminggod.mineagen.server.perception.ObservationVisibility;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputStates;
import java.util.Locale;
import java.util.function.Predicate;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.NeutralMob;
import net.minecraft.world.entity.animal.equine.AbstractHorse;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;

/**
 * animal job tame: bones for a wolf, fish for a cat, seeds for a parrot, each until it takes; a horse, donkey, mule or
 * llama by getting on until it stops throwing the rider off.
 */
public final class ServerTameController extends ServerAnimalController {
	/** A stray cat runs from a player who walks up; held fish draws it within ten blocks, while the player stands still. */
	private static final double CAT_COMES_FROM = 8.5D;
	private static final int CAT_PATIENCE_TICKS = 500, MOST_CAT_TRIES = 5;
	/** A turn faster than this near a cat frightens it. */
	private static final float CALM_TURN = 4.0F;

	private final int asked;
	private int tamed, spent, catTicks, catTries;
	private String kind = "";

	ServerTameController(AnimalJobs.Order order, long now, FarmJobs.Hands hands) {
		super(order, order.to(), now, hands);
		this.asked = order.count() == null ? 1 : order.count();
	}

	@Override
	boolean wanted(ServerPlayer player, Mob animal) {
		if (!AnimalPlan.knows(AnimalPlan.Job.TAME, id(animal)) || tame(animal)) return false;
		// Nobody sits on a foal; a pup or a kitten takes its food as a grown one does.
		return !(animal instanceof AbstractHorse) || !animal.isBaby();
	}

	@Override
	TickResult next(ServerPlayer player, long now) {
		Mob animal = target == null ? null : find(player, target);
		if (animal != null && tame(animal)) {
			if (player.getVehicle() == animal) player.stopRiding();
			tamed++;
			kind = called(animal);
			LOGGER.info("ANIMAL tamed {} {} after {} items and {} mounts", id(animal), animal.getUUID(), spent, mountsOf(animal));
			done.add(target);
			target = null;
			return running();
		}
		if (tamed >= asked) return finish(player, now);
		if (animal == null) {
			animal = pick(player, nearest(player));
			if (animal == null) return noneLeft("untamed " + name());
			target = animal.getUUID();
			catTicks = catTries = 0;
		}
		if (animal instanceof AbstractHorse horse) return after(breakIn(player, horse, now));
		Predicate<ItemStack> food = food(id(animal));
		if (slotOf(player, food) < 0) return shortOf("NO_FOOD", "no " + AnimalPlan.TAMED_WITH.get(id(animal)) + " left for the " + called(animal) + (spent > 0 ? " after " + spent + " given" : ""));
		if (animal instanceof NeutralMob wolf && wolf.isAngry()) return after(give(animal, "is angry"));
		if ("minecraft:cat".equals(id(animal)) && !near(player, animal)) return coax(player, animal, food, now);
		int before = carried(player, food);
		Click click = click(player, animal, food, now);
		spent += Math.max(0, before - carried(player, food));
		return after(click);
	}

	private TickResult after(Click click) {
		if (click == Click.GONE) target = null;
		return running();
	}

	static Predicate<ItemStack> food(String type) {
		return switch (type) {
			case "minecraft:wolf" -> stack -> stack.is(Items.BONE);
			case "minecraft:cat" -> stack -> stack.is(ItemTags.CAT_FOOD);
			case "minecraft:parrot" -> stack -> stack.is(ItemTags.PARROT_FOOD);
			default -> stack -> false;
		};
	}

	/** Close enough for the click, with the view already nearly on it: the last turn is too small to frighten a cat. */
	private static boolean near(ServerPlayer player, Mob cat) {
		Vec3 aim = ObservationVisibility.canSeeEntity(player, cat) ? ServerHerdController.clearAim(player, cat) : null;
		return aim != null && calmly(player, aim);
	}

	/** Fish in hand, up to where the cat smells it, then still until it has come; a cat that ran is gone after a few times. */
	private TickResult coax(ServerPlayer player, Mob cat, Predicate<ItemStack> fish, long now) {
		hold(player, fish);
		Vec3 last = seen.get(target);
		if (skipped.containsKey(target)) return after(Click.GONE);
		boolean sight = ObservationVisibility.canSeeEntity(player, cat);
		double off = player.position().distanceTo(last);
		if (off > CAT_COMES_FROM || !sight && off > 3.0D) {
			if (catTries >= MOST_CAT_TRIES || walksFor(target) >= 3 * MOST_CAT_TRIES) return after(give(cat, "keeps running off"));
			catTicks = 0;
			return walkTo(player, target, last, sight ? CAT_COMES_FROM - 1.5D : 3.0D, now);
		}
		if (++catTicks > CAT_PATIENCE_TICKS) {
			catTicks = 0;
			if (++catTries >= MOST_CAT_TRIES) return after(give(cat, "does not come to the fish"));
			// Another place: something may lie between.
			return walkTo(player, target, last, 4.0D, now);
		}
		calmly(player, last.add(0.0D, 0.3D, 0.0D));
		return running();
	}

	/** Turns at most {@link #CALM_TURN} degrees this tick; true once the view is that near the point. */
	private static boolean calmly(ServerPlayer player, Vec3 point) {
		ServerLookController.Angles to = ServerLookController.anglesTo(player.getEyePosition(), point);
		float yaw = AgentInputStates.shortestAngleDelta(player.getYRot(), to.yaw()), pitch = to.pitch() - player.getXRot();
		if (Math.abs(yaw) <= CALM_TURN && Math.abs(pitch) <= CALM_TURN) return true;
		OfflineAgentPlayers.actions(player).look(player.getYRot() + Mth.clamp(yaw, -CALM_TURN, CALM_TURN), player.getXRot() + Mth.clamp(pitch, -CALM_TURN, CALM_TURN));
		return false;
	}

	@Override
	TickResult finish(ServerPlayer player, long now) {
		if (tamed >= asked) return TickResult.succeeded("ANIMAL_TAMED", facts(player) + String.format(Locale.ROOT, " in %.0f s", seconds(now)) + leftAlone());
		if (shortWhy == null) noneLeft("untamed " + name());
		return TickResult.failed(shortCode, shortWhy + (tamed == 0 ? "" : "; only " + tamed + " of " + asked + " tamed") + leftAlone(), progress());
	}

	@Override
	String facts(ServerPlayer player) {
		if (tamed == 0) return spent == 0 ? "" : "gave " + spent + " item(s), not tame yet";
		boolean ridden = order.type() != null ? AnimalPlan.BROKEN_IN.contains(order.type()) : spent == 0;
		return "tamed " + tamed + " " + kind + (spent == 0 ? "" : " with " + spent + " item(s)")
				+ (ridden ? "; ride needs a saddle in the bag" : "; it sits until told: job follow makes it come along, job stay sits it down");
	}

	@Override
	double progress() {
		return Math.min(0.99D, tamed / (double) asked);
	}
}
