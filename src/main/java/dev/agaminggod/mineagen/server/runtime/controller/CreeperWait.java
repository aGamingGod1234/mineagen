package dev.agaminggod.mineagen.server.runtime.controller;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.monster.Creeper;

/**
 * Lets a lone creeper come and blow itself up, as a player does: the body stands and watches it, and the creeper instinct
 * steps out of the blast once it hisses. Then nothing is left to stop the walk or the dig again.
 */
final class CreeperWait implements ServerController {
	static final long WAIT_MS = 15_000L;
	/** Further than this, or out of sight for {@link #LOST_TICKS}, it is not coming. */
	static final double FAR = 20.0D;
	static final int LOST_TICKS = 60;

	private final Creeper creeper;
	private final long deadline;
	private final float startHealth;
	private int unseen;

	CreeperWait(Creeper creeper, float health, long deadline) {
		this.creeper = creeper;
		this.startHealth = health;
		this.deadline = deadline;
	}

	@Override
	public TickResult tick(ServerPlayer player, long now) {
		// A blast that caught the body, or an arrow from elsewhere: the model looks again.
		if (player.getHealth() < startHealth - 0.01F) return TickResult.failed("DAMAGE_TAKEN", String.format(java.util.Locale.ROOT,
				"Took %.1f damage while a creeper was near; health %.1f", startHealth - player.getHealth(), player.getHealth()), 0.0D);
		if (!creeper.isAlive() || creeper.isRemoved()) return TickResult.succeeded("TARGET_GONE", "the creeper is gone");
		boolean seen = player.hasLineOfSight(creeper);
		unseen = seen ? 0 : unseen + 1;
		if (player.distanceTo(creeper) > FAR || unseen >= LOST_TICKS) return TickResult.succeeded("TARGET_ESCAPED", "the creeper is not coming");
		if (now >= deadline) return TickResult.failed("FIGHT_TIMED_OUT", "the creeper is still there", 0.0D);
		if (seen) ServerLookController.turnToward(player, creeper.getBoundingBox().getCenter());
		return TickResult.running(0.0D);
	}

	@Override
	public void cancel(ServerPlayer player) {
	}
}
