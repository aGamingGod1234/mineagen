package dev.agaminggod.mineagen.server.runtime.controller;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.TamableAnimal;

/** animal jobs stay and follow: tells the bot's own wolves, cats and parrots to sit or to come along, one empty-handed click each. */
public final class ServerPetController extends ServerAnimalController {
	private final boolean sit;
	private final int asked;
	private int told, already;

	ServerPetController(AnimalJobs.Order order, long now, FarmJobs.Hands hands) {
		super(order, order.to(), now, hands);
		this.sit = order.job() == AnimalPlan.Job.STAY;
		this.asked = order.count() == null ? 0 : order.count();
	}

	@Override
	boolean wanted(ServerPlayer player, Mob animal) {
		return AnimalPlan.SITTING.contains(id(animal)) && player.getUUID().equals(owner(animal));
	}

	@Override
	TickResult next(ServerPlayer player, long now) {
		if (asked > 0 && told + already >= asked) return finish(player, now);
		Mob animal = target == null ? null : find(player, target);
		if (animal == null) animal = pick(player, nearest(player));
		if (animal == null) return noneLeft("own " + (order.type() == null ? "pet" : name()));
		boolean fresh = !animal.getUUID().equals(target);
		target = animal.getUUID();
		if (((TamableAnimal) animal).isOrderedToSit() == sit) {
			if (fresh) already++;
			else told++;
			done.add(target);
			target = null;
			return running();
		}
		if (click(player, animal, null, now) == Click.GONE) target = null;
		return running();
	}

	@Override
	TickResult finish(ServerPlayer player, long now) {
		if (told + already > 0 && told + already >= asked) return TickResult.succeeded("ANIMALS_TOLD", facts(player) + leftAlone());
		if (shortWhy == null) noneLeft("own " + (order.type() == null ? "pet" : name()));
		return TickResult.failed(shortCode, shortWhy + leftAlone(), progress());
	}

	@Override
	String facts(ServerPlayer player) {
		if (told + already == 0) return "";
		return told + already + " of your own " + (order.type() == null ? "pet" : name()) + "(s) " + (sit ? "sit and stay" : "come along") + (already > 0 ? " (" + already + " did before)" : "");
	}

	@Override
	boolean wantsMore(ServerPlayer player) {
		return super.wantsMore(player) && told + already == 0;
	}

	@Override
	double progress() {
		return asked == 0 ? 0.0D : Math.min(0.99D, (told + already) / (double) asked);
	}
}
