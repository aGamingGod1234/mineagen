package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.perception.ObservationVisibility;
import dev.agaminggod.mineagen.server.perception.ThreatDamage;
import dev.agaminggod.mineagen.server.perception.ThreatPerception;
import dev.agaminggod.mineagen.server.runtime.ElapsedTimeAccumulator;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.phys.Vec3;

/**
 * guard: "guard me" and "guard this place". Stays beside a player, or at a post, and fights what comes for them, then goes
 * back. A mob that goes for the body itself is met too, wherever the guarded one is by then. It knows only mobs it sees or
 * that are in clear line near it, fights what {@link CarryOnRules} says a body with a sword or axe beats, and hands back
 * with the reason when it is outmatched or hurt: the model may warn the player.
 */
public final class ServerGuardController implements ServerController {
	/** What the controller needs from the action executor. */
	public interface Hands {
		/** Stays beside the guarded player ({@link ServerFollowController}). */
		ServerController follow(long timeoutMs);

		/** The ordinary walk that places and digs nothing. */
		ServerController walk(double x, double y, double z, double tolerance, long timeoutMs);

		ServerController fight(Mob mob, float fleeAtHealth, long timeoutMs);
	}

	/** Mobs further from the guarded one than this are nobody's business yet. */
	static final double WATCH = ThreatPerception.GUARD_WATCH_RANGE;
	/** A mob is let come this near and met there, so that the body stays by the guarded one; one that shoots or blows up is gone out to. */
	static final double MEET = ThreatPerception.GUARD_MEET_RANGE;
	/** This much further off it is let go: a mob that runs down a cave is not chased into it. */
	static final double LEASH = ThreatPerception.GUARD_LEASH;
	static final double SELF = ThreatPerception.GUARD_SELF_RANGE;
	static final double AT_POST = 2.5D;
	static final int LOOK_EVERY = 5;
	/** At a post, how long it faces one way before the next. */
	static final int FACE_TICKS = 40;
	static final long FIGHT_MS = 30_000L;
	static final long WALK_MS = 60_000L;
	/** A mob it could not get at is left alone this long. */
	static final long LEFT_MS = 10_000L;
	static final int MAX_FAILURES = 3;
	/** A walk stopped by a mob it cannot make out is tried again after this. */
	static final long RETRY_MS = 2_000L;

	private final UUID wardId;
	private final String wardName;
	private final Vec3 post;
	private final long timeoutMs;
	private final Hands hands;
	private final ElapsedTimeAccumulator elapsedTime;
	private final CombatInputLease input = new CombatInputLease(100);

	private ServerController fight;
	private Mob foe;
	/** The follow or the walk back to the post. */
	private ServerController stay;
	private final Map<UUID, Long> left = new HashMap<>();
	private final Map<String, Integer> beaten = new TreeMap<>();
	private int ticks;
	private int failures;
	private long lastFailure;
	private long retryAt;
	private float healthAtStart = -1.0F;

	/** Guards the player {@code wardId}, or the place {@code post} when that is given instead. */
	public ServerGuardController(UUID wardId, String wardName, Vec3 post, long timeoutMs, long startedAt, Hands hands) {
		if ((wardId == null) == (post == null)) throw new IllegalArgumentException("guard a player or a place");
		if (timeoutMs <= 0L) throw new IllegalArgumentException("timeoutMs must be positive");
		this.wardId = wardId;
		this.wardName = wardId == null ? null : Objects.requireNonNull(wardName, "wardName must not be null");
		this.post = post;
		this.timeoutMs = timeoutMs;
		this.hands = Objects.requireNonNull(hands, "hands must not be null");
		this.elapsedTime = new ElapsedTimeAccumulator(startedAt);
	}

	@Override
	public TickResult tick(ServerPlayer player, long now) {
		long elapsed = elapsedTime.advance(now);
		if (!player.isAlive()) return end(player, TickResult.failed("AGENT_DEAD", "Agent player died; " + facts(player), 0.0D));
		if (healthAtStart < 0.0F) {
			healthAtStart = player.getHealth();
			if (CarryOnController.weaponSlot(player) < 0) {
				return end(player, TickResult.failed("GUARD_UNARMED", "You carry no sword or axe: make or fetch one first", 0.0D));
			}
		}
		if (elapsed >= timeoutMs) return end(player, TickResult.succeeded("GUARDED", facts(player)));
		ServerPlayer ward = wardId == null ? null : ((ServerLevel) player.level()).getServer().getPlayerList().getPlayer(wardId);
		boolean here = wardId == null || ward != null && ward.isAlive() && ward.level() == player.level();
		if (fight != null) {
			TickResult over = fightTick(player, here ? centre(ward) : null, now, elapsed);
			return over != null ? over : TickResult.running(progress(elapsed));
		}
		if (++ticks % LOOK_EVERY == 0 && ServerFollowController.settled(player)) {
			TickResult met = meet(player, here ? ward : null, here, elapsed);
			if (met != null) return met;
			if (fight != null) return TickResult.running(progress(elapsed));
		}
		if (elapsed < retryAt) {
			stand(player);
			return TickResult.running(progress(elapsed));
		}
		return wardId != null ? beside(player, ward, now, elapsed) : atPost(player, now, elapsed);
	}

	private Vec3 centre(ServerPlayer ward) {
		return post != null ? post : ward.position();
	}

	// What comes for them

	/** {@code here} false: the guarded player is dead or gone for now, and only what goes for the body counts. */
	private TickResult meet(ServerPlayer player, ServerPlayer ward, boolean here, long elapsed) {
		Vec3 middle = here ? centre(ward) : null;
		List<Mob> pack = threats(player, ward, middle);
		Mob next = pack.stream().filter(mob -> left.getOrDefault(mob.getUUID(), 0L) <= elapsed)
				.min(Comparator.comparingDouble(mob -> urgency(player, middle, mob))).orElse(null);
		if (next == null) return null;
		String refusal = refusal(player, pack);
		if (refusal != null) {
			return end(player, TickResult.failed("GUARD_OUTMATCHED", String.format(Locale.ROOT, "%s %s goes for %s, %.0f blocks away, and you do not fight it: %s; %s",
					type(next), next.getUUID(), next.getTarget() == player ? "you" : who(), player.distanceTo(next), refusal, facts(player)), progress(elapsed)));
		}
		drop(player);
		foe = next;
		fight = hands.fight(next, CarryOnRules.FLEE_HEALTH, Math.max(1L, Math.min(FIGHT_MS, timeoutMs - elapsed)));
		return null;
	}

	/** Why the body does not take them on, or null. One uncharged creeper is fought like the rest: left alone it walks up to the guarded one. */
	private static String refusal(ServerPlayer player, List<Mob> pack) {
		List<Mob> creepers = pack.stream().filter(mob -> mob instanceof Creeper).toList();
		if (creepers.size() > 1 || creepers.stream().anyMatch(mob -> ((Creeper) mob).isPowered())) return creepers.size() > 1 ? "several creepers" : "the creeper is charged";
		List<Mob> others = pack.stream().filter(mob -> !(mob instanceof Creeper)).toList();
		float health = player.getHealth() + player.getAbsorptionAmount();
		if (!CarryOnController.draw(player)) return "no sword or axe in hand";
		if (others.isEmpty()) return health < CarryOnRules.FIGHT_HEALTH ? String.format(Locale.ROOT, "health %.1f is too low for it", health) : null;
		double hits = others.stream().mapToDouble(mob -> ThreatDamage.expectedHit(mob, player).damage()).sum();
		return CarryOnRules.refuses(others.stream().map(ServerGuardController::type).toList(), hits, true, health, 0.0F);
	}

	/** Hostiles the body knows of that go for the guarded one or for itself, or stand close by with a clear line to them. */
	private static List<Mob> threats(ServerPlayer player, ServerPlayer ward, Vec3 middle) {
		return player.level().getEntitiesOfClass(Mob.class, player.getBoundingBox().inflate(2.0D * WATCH),
				mob -> mob.isAlive() && (onBody(player, mob) || atThem(mob, middle, 0.0D)) && hostile(mob, player, ward) && known(player, mob));
	}

	/** Goes for the body itself, from near: met wherever the guarded one is, since a guard who is beaten guards nobody. */
	private static boolean onBody(ServerPlayer player, Mob mob) {
		return mob.getTarget() == player && player.distanceTo(mob) <= (ThreatPerception.isRanged(mob) ? MEET : SELF);
	}

	private static boolean atThem(Mob mob, Vec3 middle, double more) {
		return middle != null && mob.position().distanceTo(middle) <= (ThreatPerception.isRanged(mob) || mob instanceof Creeper ? WATCH : MEET) + more;
	}

	private static boolean hostile(Mob mob, ServerPlayer player, ServerPlayer ward) {
		if (!(mob instanceof Enemy)) return false;
		if (mob.getTarget() == player || ward != null && mob.getTarget() == ward) return true;
		// A calm enderman or piglin is nobody's enemy, and one with a name tag is somebody's; anything else that sees them soon goes for them.
		return !ThreatPerception.isNeutral(mob) && !mob.hasCustomName() && (ward == null || mob.hasLineOfSight(ward));
	}

	private static boolean known(ServerPlayer player, Mob mob) {
		return ObservationVisibility.canSeeEntity(player, mob) || player.distanceTo(mob) <= WATCH && !mob.isSilent() && player.hasLineOfSight(mob);
	}

	/** The one nearest to them, or to the body it goes for, first; a mob already after somebody before one that is not yet. */
	private static double urgency(ServerPlayer player, Vec3 middle, Mob mob) {
		double toThem = middle == null ? Double.MAX_VALUE : mob.position().distanceTo(middle);
		return Math.min(toThem, onBody(player, mob) ? player.distanceTo(mob) : Double.MAX_VALUE) + (mob.getTarget() == null ? WATCH : 0.0D) + 0.1D * player.distanceTo(mob);
	}

	private TickResult fightTick(ServerPlayer player, Vec3 middle, long now, long elapsed) {
		// The body never turns its back on a mob that is on it: not when the guarded player walks on, not when they die.
		boolean strayed = foe.isAlive() && !onBody(player, foe) && !atThem(foe, middle, LEASH);
		TickResult result = strayed ? null : fight.tick(player, now);
		if (result != null && result.state() == State.RUNNING) return null;
		fight.cancel(player);
		fight = null;
		Mob mob = foe;
		foe = null;
		if (!mob.isAlive()) {
			beaten.merge(type(mob), 1, Integer::sum);
			failures = 0;
		}
		else if (strayed || CarryOnRules.OUT_OF_REACH.contains(result.reasonCode()) || CarryOnRules.FIGHT_OVER.contains(result.reasonCode())) left.put(mob.getUUID(), elapsed + LEFT_MS);
		else if (result.state() != State.SUCCEEDED) {
			return end(player, TickResult.failed(result.reasonCode(), "Guarding " + who() + ": " + result.message() + "; " + facts(player), progress(elapsed)));
		}
		return null;
	}

	// Staying

	private TickResult beside(ServerPlayer player, ServerPlayer ward, long now, long elapsed) {
		if (stay == null) stay = hands.follow(timeoutMs - elapsed);
		TickResult result = stay.tick(player, now);
		return result.state() == State.RUNNING ? TickResult.running(progress(elapsed)) : stayEnded(player, ward, result, elapsed);
	}

	private TickResult atPost(ServerPlayer player, long now, long elapsed) {
		if (stay == null) {
			if (player.position().distanceTo(post) <= AT_POST + 1.0D) {
				failures = 0;
				watch(player);
				return TickResult.running(progress(elapsed));
			}
			input.release();
			stay = hands.walk(post.x, post.y, post.z, AT_POST - 1.0D, WALK_MS);
		}
		TickResult result = stay.tick(player, now);
		if (result.state() == State.RUNNING) return TickResult.running(progress(elapsed));
		if (result.state() == State.SUCCEEDED && player.position().distanceTo(post) <= AT_POST + 1.0D) {
			drop(player);
			return TickResult.running(progress(elapsed));
		}
		return stayEnded(player, null, result, elapsed);
	}

	/** The walk stopped: for a mob it is met, else the way is tried again a few times before the model hears of it. */
	private TickResult stayEnded(ServerPlayer player, ServerPlayer ward, TickResult result, long elapsed) {
		drop(player);
		if (CarryOnRules.kind(result.reasonCode()) == CarryOnRules.Kind.MOB) {
			boolean here = wardId == null || ward != null && ward.isAlive() && ward.level() == player.level();
			TickResult met = meet(player, here ? ward : null, here, elapsed);
			if (met != null) return met;
			if (fight != null) return TickResult.running(progress(elapsed));
			if (elapsed - lastFailure > LEFT_MS) failures = 0;
			lastFailure = elapsed;
			retryAt = elapsed + RETRY_MS;
			if (++failures <= MAX_FAILURES) return TickResult.running(progress(elapsed));
		}
		if (result.state() == State.SUCCEEDED) {
			if (wardId != null) return end(player, TickResult.succeeded("GUARDED", facts(player)));
			if (++failures <= MAX_FAILURES) return TickResult.running(progress(elapsed));
			return end(player, TickResult.failed("NO_ROUTE", "No way back to the post: the walk ends short of it; " + facts(player), progress(elapsed)));
		}
		return end(player, TickResult.failed(result.reasonCode(), "Guarding " + who() + ": " + result.message() + "; " + facts(player), progress(elapsed)));
	}

	/** At the post: stands and looks one way after another. */
	private void watch(ServerPlayer player) {
		double way = Math.toRadians(ticks / FACE_TICKS % 4 * 90.0D);
		stand(player);
		ServerLookController.turnToward(player, player.getEyePosition().add(-Math.sin(way) * 8.0D, 0.0D, Math.cos(way) * 8.0D));
	}

	private void stand(ServerPlayer player) {
		input.apply(player, new AgentInputState(0.0F, 0.0F, false, false, false, false, false, player.getYRot(), Mth.clamp(player.getXRot(), -90.0F, 90.0F),
				player.getInventory().getSelectedSlot(), InteractionHand.MAIN_HAND));
	}

	// Ends

	private String who() {
		return wardId != null ? wardName : String.format(Locale.ROOT, "the place %.0f,%.0f,%.0f", post.x, post.y, post.z);
	}

	private String facts(ServerPlayer player) {
		StringBuilder killed = new StringBuilder();
		beaten.forEach((type, count) -> killed.append(killed.isEmpty() ? "" : ", ").append(count).append(' ').append(type));
		return "Guarded " + who() + "; beaten: " + (killed.isEmpty() ? "nothing came" : killed) + String.format(Locale.ROOT, "; health %.1f, was %.1f", player.getHealth(), healthAtStart);
	}

	private static String type(Mob mob) {
		return BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType()).toString();
	}

	private double progress(long elapsed) {
		return Mth.clamp((double) elapsed / timeoutMs, 0.0D, 0.99D);
	}

	private void drop(ServerPlayer player) {
		if (stay != null) stay.cancel(player);
		stay = null;
		input.release();
	}

	private TickResult end(ServerPlayer player, TickResult result) {
		cancel(player);
		return result;
	}

	@Override
	public void cancel(ServerPlayer player) {
		if (fight != null) fight.cancel(player);
		fight = null;
		foe = null;
		drop(player);
	}

	@Override
	public void resumed(ServerPlayer player) {
		if (fight != null) fight.resumed(player);
		if (stay != null) stay.resumed(player);
	}
}
