package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.server.Switches;
import java.util.UUID;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;

/** Picks the controller for an animal order's job (switch work.animals). */
public final class AnimalJobs {
	private static final int DEFAULT_RADIUS = 16;
	/** Water is looked for cell by cell, so the ground is kept smaller than for animals. */
	private static final int FISH_RADIUS = 24;

	private AnimalJobs() {
	}

	/** One animal order as asked. {@code to}: where to lead or ride, else the ground to look for the animal. */
	record Order(AnimalPlan.Job job, String type, UUID only, Integer count, BlockPos to, int radius, boolean allowed, long timeoutMs) { }

	public static ServerController start(String jobName, String what, Integer count, BlockPos to, Integer radius, boolean allowed, long timeoutMs, long now, FarmJobs.Hands hands, Consumer<ServerPlayer> useHeld) {
		AnimalPlan.Job job = AnimalPlan.Job.parse(jobName);
		boolean fishes = Switches.get("work.fishing");
		if (job == null || job == AnimalPlan.Job.FISH && !fishes) throw new AgentDomainException("INVALID_ANIMAL_JOB", "job must be tame, lead, ride, stay or follow" + (fishes ? ", or fish" : ""));
		if (job == AnimalPlan.Job.FISH) {
			String kind = FishPlan.wanted(what);
			if (kind != null && kind.isEmpty()) throw new AgentDomainException("INVALID_ANIMAL_TARGET", what + " is nothing to catch with a rod: cod, salmon, tropical_fish, pufferfish, or leave what out for any fish");
			return new ServerFishController(new Order(job, kind, null, count, to, radius == null ? DEFAULT_RADIUS : Math.min(radius, FISH_RADIUS), allowed, timeoutMs), kind, now, hands, useHeld);
		}
		UUID only = uuid(what);
		String type = what == null || only != null ? null : type(what);
		if (what != null && only == null && (type == null || !AnimalPlan.knows(job, type))) throw new AgentDomainException("INVALID_ANIMAL_TARGET", what + " is nothing to " + switch (job) {
			case TAME -> "tame: wolf, cat, parrot, horse, donkey, mule or llama";
			case RIDE -> "ride: horse, donkey, mule or camel";
			case STAY, FOLLOW -> "tell to " + job.wireName() + ": your own wolf, cat or parrot";
			case LEAD, FISH -> "lead: name an animal, or its uuid";
		});
		if (what == null && (job == AnimalPlan.Job.TAME || job == AnimalPlan.Job.LEAD)) throw new AgentDomainException("INVALID_ANIMAL_TARGET", "say what animal to " + job.wireName());
		if (job == AnimalPlan.Job.LEAD && to == null) throw new AgentDomainException("INVALID_ANIMAL_TARGET", "lead needs x,y,z: where to bring the animal");
		Order order = new Order(job, type, only, count, to, radius == null ? DEFAULT_RADIUS : radius, allowed, timeoutMs);
		return switch (job) {
			case TAME -> new ServerTameController(order, now, hands);
			case STAY, FOLLOW -> new ServerPetController(order, now, hands);
			case LEAD -> new ServerLeadController(order, now, hands);
			case RIDE -> new ServerRideController(order, now, hands);
			case FISH -> throw new IllegalStateException("fish has its own order");
		};
	}

	private static String type(String what) {
		for (String name : AnimalPlan.names(what)) {
			Identifier id = Identifier.tryParse(name);
			if (id != null && BuiltInRegistries.ENTITY_TYPE.containsKey(id)) return name;
		}
		return null;
	}

	private static UUID uuid(String what) {
		if (what == null || what.length() != 36) return null;
		try {
			return UUID.fromString(what);
		} catch (IllegalArgumentException no) {
			return null;
		}
	}
}
