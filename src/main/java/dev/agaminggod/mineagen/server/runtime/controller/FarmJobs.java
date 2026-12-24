package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.agent.AgentDomainException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

/** Picks the controller for a farm order's job. */
public final class FarmJobs {
	private static final int DEFAULT_RADIUS = 10;

	private FarmJobs() {
	}

	/** The executor's ordinary gated actions; each throws its refusal. */
	public interface Hands {
		ServerController breakBlock(ServerPlayer body, BlockPos at, long timeoutMs);

		/** One right click with the held item. */
		void useBlock(ServerPlayer body, BlockPos at, Direction face);

		/** One right click on the entity at the point aimed for. */
		void useEntity(ServerPlayer body, Entity target, net.minecraft.world.phys.Vec3 aim);

		boolean mayTake(ServerPlayer body, Entity item);
	}

	public static ServerController start(String jobName, String what, Integer count, BlockPos at, Integer radius, long timeoutMs, long now, Hands hands) {
		FarmPlan.Job job = FarmPlan.Job.parse(jobName);
		if (job == null) throw new AgentDomainException("INVALID_FARM_JOB", "job must be crops, breed, shear, milk or trees");
		if (!FarmPlan.knows(job, what)) throw new AgentDomainException("INVALID_FARM_TARGET", what + " is nothing farm can " + switch (job) {
			case CROPS -> "plant: wheat, carrots, potatoes, beetroots or nether_wart (melons, pumpkins and sugar cane are cut with what left out)";
			case BREED -> "breed: cow, mooshroom, sheep, goat, pig, chicken or rabbit";
			case SHEAR -> "shear: sheep";
			case MILK -> "milk: cow, mooshroom or goat";
			case TREES -> "grow: " + String.join(", ", FarmPlan.SPECIES.stream().sorted().toList());
		});
		int reach = radius == null ? DEFAULT_RADIUS : radius;
		return switch (job) {
			case CROPS -> new ServerFarmController(what, count, at, reach, timeoutMs, now, hands);
			case TREES -> new ServerGroveController(what, count, at, reach, timeoutMs, now, hands);
			default -> new ServerHerdController(job, what, count, at, reach, timeoutMs, now, hands);
		};
	}
}
