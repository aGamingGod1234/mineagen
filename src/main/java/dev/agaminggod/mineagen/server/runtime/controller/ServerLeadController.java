package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.server.perception.ObservationVisibility;
import dev.agaminggod.mineagen.server.runtime.TargetSightline;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

/**
 * animal job lead: puts leads on the animals, or holds out their food when there is no lead, brings them to the place
 * and waits for the slow ones. There they are let go inside a pen, else tied to a fence, else kept on the lead.
 */
public final class ServerLeadController extends ServerAnimalController {
	/** A lead pulls from 6 blocks on and snaps at 12; food is followed from 10. */
	private static final double LAGS = 7.0D, CAUGHT_UP = 3.5D;
	private static final int WAIT_TICKS = 100, MOST_BACK = 6, FENCE_REACH = 4, MOST_TIES = 4;
	private static final double THERE = 2.0D;

	private final int asked;
	/** The animals on the way, and those brought there. */
	private final Set<UUID> led = new LinkedHashSet<>(), brought = new LinkedHashSet<>();
	private final Map<UUID, Integer> backs = new HashMap<>();
	private boolean onLead, going, waiting, there;
	private int waited, ties;
	private double least = Double.POSITIVE_INFINITY;
	private String left = "";

	ServerLeadController(AnimalJobs.Order order, long now, FarmJobs.Hands hands) {
		super(order, null, now, hands);
		this.asked = order.count() == null ? 1 : order.count();
	}

	@Override
	boolean wanted(ServerPlayer player, Mob animal) {
		return animal.canBeLeashed() && !(animal instanceof TamableAnimal pet && pet.isOrderedToSit());
	}

	private static final Predicate<ItemStack> LEAD = stack -> stack.is(Items.LEAD);

	private static Predicate<ItemStack> food(Mob animal) {
		return stack -> animal instanceof Animal eater && eater.isFood(stack);
	}

	private boolean follows(ServerPlayer player, Mob animal) {
		return onLead ? animal.isLeashed() && animal.getLeashHolder() == player : led.contains(animal.getUUID());
	}

	/** Those still behind the body, by its own eyes or the lead in its hand. */
	private List<Mob> behind(ServerPlayer player) {
		return led.stream().map(id -> player.level().getEntity(id)).filter(one -> one instanceof Mob mob && mob.isAlive()).map(one -> (Mob) one).toList();
	}

	private double furthest(ServerPlayer player) {
		return behind(player).stream().mapToDouble(player::distanceTo).max().orElse(0.0D);
	}

	@Override
	boolean breaksOffWalk(ServerPlayer player) {
		return going && furthest(player) > LAGS;
	}

	/** The gate stays open until the animals are through and let go. */
	@Override
	boolean mayShutGates(ServerPlayer player) {
		return led.isEmpty();
	}

	@Override
	TickResult next(ServerPlayer player, long now) {
		if (there) return settle(player, now);
		if (!going) {
			TickResult gathered = gather(player, now);
			if (gathered != null) return gathered;
			if (led.isEmpty()) return null;
			going = true;
			LOGGER.info("ANIMAL leading {} on {} to {}", led.size(), onLead ? "leads" : "food", order.to());
		}
		return bring(player, now);
	}

	/** Null when enough follow, or no more can be had. */
	private TickResult gather(ServerPlayer player, long now) {
		if (led.size() + brought.size() >= asked) return null;
		Mob animal = target == null ? null : find(player, target);
		if (animal == null) animal = pick(player, nearest(player));
		if (animal == null) return noneLeft(name() + " that can be led");
		target = animal.getUUID();
		if (animal.isLeashed() && animal.getLeashHolder() == player) {
			onLead = true;
			return follow(animal);
		}
		if (slotOf(player, LEAD) >= 0) {
			// Taken off the fence or from the hand that holds it first: a click with a lead on a led animal lets it go.
			if (click(player, animal, LEAD, now) == Click.GONE) target = null;
			return running();
		}
		if (onLead) return shortOf("NO_LEAD", "no more leads in the bag (5 string make two)");
		if (slotOf(player, food(animal)) < 0) return shortOf("NO_LEAD", "no lead in the bag for the " + called(animal) + ", nor food it follows");
		hold(player, food(animal));
		if (player.distanceTo(animal) <= CAUGHT_UP) return follow(animal);
		if (skipped.containsKey(target) || walksFor(target) >= 5) {
			give(animal, "could not get to it");
			target = null;
			return running();
		}
		return walkTo(player, target, seen.get(target), 2.5D, now);
	}

	private TickResult follow(Mob animal) {
		led.add(animal.getUUID());
		done.add(animal.getUUID());
		target = null;
		return running();
	}

	private TickResult bring(ServerPlayer player, long now) {
		for (UUID id : Set.copyOf(led)) {
			if (player.level().getEntity(id) instanceof Mob animal && animal.isAlive() && follows(player, animal)) continue;
			lost(player, id, player.level().getEntity(id) instanceof Mob animal && animal.isAlive() ? "the lead came off" : "died on the way");
			return running();
		}
		if (led.isEmpty()) {
			going = false;
			return running();
		}
		if (!onLead && !hold(player, food(behind(player).getFirst()))) return shortOf("NO_FOOD", "the food it followed is gone");
		double far = furthest(player);
		if (far > LAGS) waiting = true;
		if (waiting) return await(player, far, now);
		Vec3 to = Vec3.atBottomCenterOf(order.to());
		double off = player.position().distanceTo(to);
		if (off <= THERE + 0.5D) {
			there = true;
			waited = 0;
			return running();
		}
		// A walk ends after half a minute; one that got closer is no failed one.
		if (off < least - 3.0D) {
			least = off;
			reached(order.to());
		}
		if (skipped.containsKey(order.to()) || walksFor(order.to()) >= 12) return stop(player, "NO_WAY_THERE", String.format(Locale.ROOT, "Still %.0f blocks from %s (%s)", off, cell(order.to()), skipped.getOrDefault(order.to(), "no closer")));
		return walkTo(player, order.to(), to, THERE, now);
	}

	/** Stands until the last one has come up, then goes back for it; one that will not come is left. */
	private TickResult await(ServerPlayer player, double far, long now) {
		if (far <= CAUGHT_UP + (onLead ? 1.5D : 0.0D)) {
			waiting = false;
			waited = 0;
			return running();
		}
		Mob last = behind(player).stream().max(Comparator.comparingDouble(player::distanceTo)).orElseThrow();
		if (ObservationVisibility.canSeeEntity(player, last)) ServerLookController.turnToward(player, last.position().add(0.0D, 0.7D, 0.0D));
		if (++waited < WAIT_TICKS) return running();
		waited = 0;
		int back = backs.merge(last.getUUID(), 1, Integer::sum);
		if (back > MOST_BACK) {
			lost(player, last.getUUID(), "would not come along");
			return running();
		}
		// Back past it, so the lead pulls it another way round what it hangs on.
		return walkTo(player, "back " + back + " " + last.getUUID(), last.position(), 1.5D, now);
	}

	private void lost(ServerPlayer player, UUID id, String why) {
		led.remove(id);
		waiting = false;
		Mob animal = find(player, id);
		if (animal != null) witness(player, animal.blockPosition(), Set.of());
		// Once more with another lead; the second time it stays where it is.
		if (animal != null && backs.merge(id, 1, Integer::sum) <= MOST_BACK && "the lead came off".equals(why)) {
			done.remove(id);
			going = false;
			return;
		}
		skip(id, (animal == null ? id.toString() : called(animal) + " " + id) + ": " + why);
		going = !led.isEmpty();
	}

	/** At the place: waits for them to be beside the body, then lets go, ties or holds on. */
	private TickResult settle(ServerPlayer player, long now) {
		if (led.isEmpty()) return finish(player, now);
		List<Mob> here = behind(player);
		boolean apart = here.stream().anyMatch(one -> player.distanceTo(one) > CAUGHT_UP + 1.0D || ServerHerdController.fenced(player, player.position(), one.position()));
		if (apart && ++waited < 2 * WAIT_TICKS) {
			if (!onLead && !here.isEmpty()) hold(player, food(here.getFirst()));
			return running();
		}
		boolean pen = AnimalPlan.penned(order.to(), at -> ground(player, at));
		if (!onLead) return settled(pen ? "in the pen" : "it followed the food and is free to wander off");
		if (pen && !apart) {
			Mob held = here.stream().filter(one -> one.isLeashed() && one.getLeashHolder() == player).findFirst().orElse(null);
			if (held == null) return settled("let go in the pen");
			seen.put(held.getUUID(), held.position());
			Click click = click(player, held, null, now);
			if (click == Click.DONE) {
				witness(player, held.blockPosition(), Set.of());
				own(player, held);
			}
			// It cannot be let go here, so it stays on the lead.
			return click == Click.GONE ? settled("in the pen, still on your lead") : running();
		}
		if (here.stream().noneMatch(one -> one.getLeashHolder() == player)) {
			for (Mob one : here) own(player, one);
			return settled("tied to the fence at " + left);
		}
		BlockPos post = ties >= MOST_TIES ? null : fenceNear(player);
		if (post == null) return settled("still on your lead: hold on to it, tie it to a fence or let it go; the lead snaps 12 blocks away");
		for (Direction face : Direction.values()) {
			Vec3 aim = TargetSightline.block(player.level(), CollisionContext.of(player), player.getEyePosition(), post, player.blockInteractionRange(), face);
			if (aim == null) continue;
			emptyHand(player);
			if (!readyToClick(player, aim)) return running();
			ties++;
			left = cell(post);
			try {
				hands.useBlock(player, post, face);
			} catch (AgentDomainException refused) {
				LOGGER.info("ANIMAL tie refused {} at {}", refused.code(), left);
			}
			clicked(player, false);
			return running();
		}
		ties++;
		return walkTo(player, "post " + ties, Vec3.atBottomCenterOf(post), 2.0D, now);
	}

	private BlockPos fenceNear(ServerPlayer player) {
		BlockPos best = null;
		for (BlockPos at : BlockPos.betweenClosed(order.to().offset(-FENCE_REACH, -1, -FENCE_REACH), order.to().offset(FENCE_REACH, 2, FENCE_REACH))) {
			BlockState state = known(player, at);
			if (state != null && blockId(state).endsWith("_fence") && (best == null || at.distSqr(player.blockPosition()) < best.distSqr(player.blockPosition()))) best = at.immutable();
		}
		return best;
	}

	/** The result comes once the gate behind them is shut and the leads are picked up. */
	private TickResult settled(String how) {
		left = how;
		brought.addAll(led);
		led.clear();
		LOGGER.info("ANIMAL brought {} to {}: {}", brought.size(), order.to(), how);
		return null;
	}

	@Override
	TickResult finish(ServerPlayer player, long now) {
		if (!brought.isEmpty() && brought.size() >= asked) return TickResult.succeeded("ANIMALS_LED", facts(player) + String.format(Locale.ROOT, " in %.0f s", seconds(now)) + leftAlone());
		if (shortWhy == null) noneLeft(name() + " that can be led");
		return TickResult.failed(shortCode, shortWhy + (brought.isEmpty() ? "" : "; only " + facts(player)) + leftAlone(), progress());
	}

	@Override
	String facts(ServerPlayer player) {
		if (!brought.isEmpty()) return "brought " + brought.size() + " " + name() + "(s) to " + cell(order.to()) + ", " + left;
		return led.isEmpty() ? "" : led.size() + " " + name() + "(s) " + (onLead ? "on the lead" : "following the food") + " at " + cell(player.blockPosition());
	}

	@Override
	boolean wantsMore(ServerPlayer player) {
		return super.wantsMore(player) && led.isEmpty() && brought.isEmpty();
	}

	@Override
	double progress() {
		return Math.min(0.99D, (brought.size() + 0.5D * led.size()) / asked);
	}
}
