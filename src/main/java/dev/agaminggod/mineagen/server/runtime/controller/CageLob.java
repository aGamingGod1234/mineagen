package dev.agaminggod.mineagen.server.runtime.controller;

import com.google.gson.JsonObject;
import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.mixin.AbstractArrowInvoker;
import dev.agaminggod.mineagen.server.Switches;
import dev.agaminggod.mineagen.server.perception.CrystalCage;
import dev.agaminggod.mineagen.server.runtime.ElapsedTimeAccumulator;
import dev.agaminggod.mineagen.server.runtime.GameClock;
import dev.agaminggod.mineagen.server.runtime.ServerProtectionPolicy;
import dev.agaminggod.mineagen.server.runtime.transaction.ServerTransactionAdapter;
import dev.agaminggod.mineagen.server.runtime.transaction.ServerTransactionAdapter.TickResult;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;
import java.util.UUID;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * end.cageLob: use_ranged at a caged End crystal, shot from the ground. The arrow goes up steeply and falls through the
 * barred top, whose holes let about three arrows in four through; nobody climbs to the cage. A softer draw scatters
 * less, because the arrow flies a shorter way, so the draw is chosen with the angle.
 */
public final class CageLob implements ServerTransactionAdapter.ActiveTransaction {
	private static final Logger LOGGER = LoggerFactory.getLogger(CageLob.class);

	/** A shot: how long the bow is drawn, how many of 100 arrows would hit, and how long one flies. */
	record Lob(int drawTicks, double share, double flightTicks) { }

	/** SpikeFeature: bars stand 2 blocks out from one below the crystal to two above it; that top layer is all bars. */
	private static final double WALL = 2.0D, FOOT = -1.0D, ROOF = 2.0D, TOP = 3.0D;
	/** CrossCollisionBlock: half of an iron bar's 2/16 thickness. */
	private static final double BAR = 1.0D / 16.0D;
	/** The crystal's box (2 wide, 2 high) with the margin an arrow hits it by. */
	private static final double HALF = 1.0D + RangedShotCheck.HIT_MARGIN, HEAD = 2.0D + RangedShotCheck.HIT_MARGIN;
	/** Half the width of the pillar's top: the thinnest pillars, which hold the cages, reach 2 blocks from their middle. */
	private static final double PILLAR = 2.5D;
	/** The softest and the full draw (BowItem: full after 20 ticks). */
	static final int SOFTEST = 12, FULL = 20;
	private static final int SAMPLES = 160;
	private static final double STEEPEST = Math.toRadians(89.0D), FLATTEST = Math.toRadians(45.0D), DEGREE = Math.toRadians(1.0D);
	/** Below this share an order would mostly waste arrows: say where to stand instead. */
	static final double WORTH = 0.15D;
	/** The crystal's blast (power 6) reaches 12 blocks. */
	static final double BLAST = 12.0D;
	/** An arrow is about 3 seconds in the air, so a second follows the first, and no more until one is down. */
	private static final int IN_THE_AIR = 2;
	private static final int MOST_ARROWS = 14;
	private static final int LATE_TICKS = 2, FLIGHT_TICKS = 160, MOST_DRY = 3;
	private static final long LEAST_MS = 30_000L, MOST_MS = 60_000L;
	private static final double STILL_SQR = 0.01D * 0.01D, MOVED_SQR = 1.0D;

	private static final double[] CRYSTAL = {-HALF, -RangedShotCheck.HIT_MARGIN, -HALF, HALF, HEAD, HALF};
	private static final double[][] CAGE = cage();

	private static double[][] cage() {
		// Bars as boxes about the crystal's feet: the roof's five lines each way, then the four walls.
		List<double[]> bars = new ArrayList<>();
		for (int line = -2; line <= 2; line++) {
			bars.add(new double[] {-WALL, ROOF, line - BAR, WALL, TOP, line + BAR});
			bars.add(new double[] {line - BAR, ROOF, -WALL, line + BAR, TOP, WALL});
		}
		for (double side : new double[] {-WALL, WALL}) {
			bars.add(new double[] {-WALL, FOOT, side - BAR, WALL, TOP, side + BAR});
			bars.add(new double[] {side - BAR, FOOT, -WALL, side + BAR, TOP, WALL});
		}
		bars.add(new double[] {-PILLAR, -64.0D, -PILLAR, PILLAR, FOOT, PILLAR});
		return bars.toArray(new double[0][]);
	}

	private final ServerPlayer player;
	private final EndCrystal crystal;
	private final InteractionHand hand;
	private final long timeoutMs;
	private final Float fleeAtHealth;
	private final ElapsedTimeAccumulator elapsedTime;
	private final HazardEntry hazard = new HazardEntry();
	private final ServerTransactionAdapter.TerminalGate terminal = new ServerTransactionAdapter.TerminalGate();
	private final List<Flight> flying = new ArrayList<>();
	private Vec3 stood;
	private Lob lob;
	private boolean drawing;
	private int loosed, barred, wide, other, dry;

	private static final class Flight {
		final AbstractArrow arrow;
		int ticks;
		Flight(AbstractArrow arrow) { this.arrow = arrow; }
	}

	public static boolean on() { return Switches.get("end.cageLob"); }

	/** Whether this use_ranged is one for the high shot: a caged crystal, no aim of the player's own, no open line to it. */
	public static boolean wanted(ServerPlayer player, JsonObject arguments) {
		if (!on() || arguments.has("aimX") || !arguments.has("targetId")) return false;
		Entity target;
		try { target = player.level().getEntity(UUID.fromString(arguments.get("targetId").getAsString())); }
		catch (IllegalArgumentException invalid) { return false; }
		return target instanceof EndCrystal crystal && crystal.isAlive() && CrystalCage.of(player.level(), crystal) != null
				&& !RangedShotCheck.straight(player, crystal).startsWith("clear:") && best(player, crystal) != null;
	}

	public CageLob(ServerPlayer player, JsonObject arguments, ServerProtectionPolicy protection) {
		this.player = player;
		this.crystal = (EndCrystal) ServerRangedUseController.resolveRangedTarget(player, arguments.get("targetId").getAsString());
		var targetFacts = ServerRangedUseController.TargetFacts.from(crystal, protection.mayUseRangedWeapon(player, crystal));
		if (!targetFacts.eligible())
			throw new AgentDomainException("RANGED_TARGET_DENIED", "Ranged target is protected, invulnerable, or not projectile-hittable");
		int slot = ServerRangedUseController.heldBow(player) ? -1 : ServerRangedUseController.hotbarBowSlot(player);
		this.hand = slot >= 0 ? InteractionHand.MAIN_HAND : ServerRangedUseController.bowHand(player);
		ItemStack bow = slot >= 0 ? player.getInventory().getItem(slot) : player.getItemInHand(hand);
		if (!(bow.getItem() instanceof BowItem)) throw new AgentDomainException("BOW_NOT_EQUIPPED", "A bow must be held in either hand");
		if (!ServerRangedUseController.canStartBowUse(!player.getProjectile(bow).isEmpty(), player.hasInfiniteMaterials()))
			throw new AgentDomainException("PROJECTILE_REQUIRED", "Vanilla bow use requires an owned arrow");
		this.stood = player.position();
		this.lob = best(player, crystal);
		if (lob == null) throw new AgentDomainException("TARGET_OBSTRUCTED", advice(player, crystal));
		this.timeoutMs = Math.min(MOST_MS, Math.max(LEAST_MS, arguments.has("timeoutMs") ? arguments.get("timeoutMs").getAsLong() : 0L));
		this.fleeAtHealth = arguments.has("fleeAtHealth") ? arguments.get("fleeAtHealth").getAsFloat() : null;
		this.elapsedTime = new ElapsedTimeAccumulator(GameClock.nowMs());
		this.hazard.observe(player);
		if (slot >= 0) player.getInventory().setSelectedSlot(slot);
		LOGGER.info("[cage-lob] {} shoots over the cage at {} from {} blocks out: a draw of {} ticks, {} of 100 arrows should hit",
				player.getScoreboardName(), crystal.blockPosition().toShortString(), Math.round(out(player.position(), crystal)), lob.drawTicks(), Math.round(lob.share() * 100.0D));
	}

	/** Whether the bow is what the player is using now. */
	private boolean drawn() {
		return player.isUsingItem() && player.getUsedItemHand() == hand && player.getUseItem().getItem() instanceof BowItem;
	}

	/** Whether the shooting hand holds a bow, after taking one from the hotbar when it does not. */
	private boolean takeBow() {
		if (player.getItemInHand(hand).getItem() instanceof BowItem) return true;
		int slot = hand == InteractionHand.MAIN_HAND ? ServerRangedUseController.hotbarBowSlot(player) : -1;
		if (slot < 0) return false;
		player.getInventory().setSelectedSlot(slot);
		return true;
	}

	private boolean hasArrow() {
		return ServerRangedUseController.canStartBowUse(!player.getProjectile(player.getItemInHand(hand)).isEmpty(), player.hasInfiniteMaterials());
	}

	@Override
	public TickResult tick(long nowEpochMs) {
		TickResult existing = terminal.terminalResult();
		if (existing != null) return existing;
		long elapsed = elapsedTime.advance(nowEpochMs);
		if (!player.isAlive()) return stop(TickResult.failed("AGENT_DEAD", "Agent player died while shooting at the caged crystal"));
		String hazardCode = hazard.observe(player);
		if (hazardCode != null) return stop(TickResult.failed(hazardCode, CombatMoveText.hazardStop(hazardCode, player, "use_ranged")));
		boolean struck = watchArrows();
		if (!crystal.isAlive()) return stop(struck
				? TickResult.succeeded("TARGET_KILLED", "The caged crystal broke or died: an arrow fell on it through the barred top")
				: TickResult.succeeded("TARGET_KILLED", "The target broke or died (something else did it; your arrow impact not confirmed)"));
		if (fleeAtHealth != null && CombatPlanning.shouldBailOut(player.getHealth(), fleeAtHealth))
			return stop(TickResult.failed("LOW_HEALTH_BAILOUT", "Health is at the floor you gave; the caged crystal still stands"));
		if (elapsed >= timeoutMs)
			return stop(TickResult.timedOut("RANGED_VOLLEY_TIMED_OUT", String.format(Locale.ROOT, "The caged crystal still stands after %.0f s", timeoutMs / 1000.0D)));
		drawing = drawing && drawn();
		if (!drawing) {
			// A reflex may have left something else in the hand, or still be using it (food, the shield).
			if (player.isUsingItem()) return TickResult.running();
			if (!takeBow()) return !flying.isEmpty() ? TickResult.running() : stop(TickResult.failed("BOW_NOT_EQUIPPED", "No bow is left in either hand or the hotbar"));
		}
		if (dry >= MOST_DRY) return stop(TickResult.failed("RANGED_USE_NOT_STARTED", "The bow loosed no arrow " + dry + " times in a row"));
		if (loosed >= MOST_ARROWS || !drawing && !hasArrow()) {
			// The last arrows may still come down on it.
			if (!flying.isEmpty()) return TickResult.running();
			return stop(loosed >= MOST_ARROWS
					? TickResult.failed("RANGED_VOLLEY_TIMED_OUT", "The caged crystal still stands; try from another spot nearer to the pillar")
					: TickResult.failed("OUT_OF_ARROWS", "No arrow left to loose"));
		}
		if (player.position().distanceToSqr(stood) > MOVED_SQR) {
			stood = player.position();
			lob = best(player, crystal);
			if (lob == null) return stop(TickResult.failed("TARGET_OBSTRUCTED", "Moved off the spot. " + advice(player, crystal)));
		}
		shoot();
		return TickResult.running();
	}

	/** One tick of the bow: turn up first, then draw, and let go on the planned tick. */
	private void shoot() {
		int held = drawing ? player.getTicksUsingItem() : 0;
		if (held > lob.drawTicks() + LATE_TICKS) {
			// Held too long to be the soft shot planned: put the bow down and draw again.
			player.stopUsingItem();
			drawing = false;
			held = 0;
		}
		Vec3 aim = aim(player.getEyePosition(), crystal.position(), Math.max(lob.drawTicks(), held));
		if (aim == null) return;
		boolean onAim = ServerLookController.turnToward(player, aim);
		if (!drawing) {
			if (!onAim || !still() || flying.size() >= IN_THE_AIR) return;
			InteractionResult result = player.gameMode.useItem(player, player.level(), player.getItemInHand(hand), hand);
			drawing = result.consumesAction() && drawn();
			if (!drawing) dry++;
			return;
		}
		if (held < lob.drawTicks() || !onAim || !still()) return;
		int before = ServerRangedUseController.globalEntityIdBaseline(player.level());
		player.releaseUsingItem();
		drawing = false;
		AbstractArrow arrow = ServerRangedUseController.newestOwnedArrow(player, before);
		if (arrow == null) { dry++; return; }
		dry = 0;
		loosed++;
		flying.add(new Flight(arrow));
	}

	/** An arrow takes on the shooter's own motion: shoot only standing still. */
	private boolean still() {
		return player.onGround() && player.getKnownMovement().horizontalDistanceSqr() < STILL_SQR;
	}

	/** Settles the arrows that came down; true when one of them struck the crystal. */
	private boolean watchArrows() {
		boolean struck = false;
		for (var each = flying.iterator(); each.hasNext(); ) {
			Flight flight = each.next();
			flight.ticks++;
			if (((ArrowImpactReceipt) flight.arrow).mineagen$struck(crystal)) {
				struck = true;
				each.remove();
			} else if (flight.arrow.isRemoved() || flight.ticks > FLIGHT_TICKS) {
				other++;
				each.remove();
			} else if (((AbstractArrowInvoker) flight.arrow).mineagen$isInGround()) {
				Vec3 offset = flight.arrow.position().subtract(crystal.position());
				if (Math.max(Math.abs(offset.x), Math.abs(offset.z)) < WALL + 1.0D && offset.y > FOOT - 0.5D) barred++; else wide++;
				each.remove();
			}
		}
		return struck;
	}

	private TickResult stop(TickResult result) {
		put();
		String report = String.format(Locale.ROOT, "%s; shot from the ground over the cage: %d arrow%s loosed in %.1f s, %d stuck in the bars, %d fell beside the pillar%s",
				result.message(), loosed, loosed == 1 ? "" : "s", elapsedTime.advance(GameClock.nowMs()) / 1000.0D, barred, wide,
				other + flying.size() == 0 ? "" : ", " + (other + flying.size()) + " not seen to land");
		LOGGER.info("[cage-lob] {} {}: {}", player.getScoreboardName(), result.reasonCode(), report);
		return terminal.finish(new TickResult(result.state(), result.reasonCode(), report));
	}

	private void put() {
		if (drawing && drawn()) player.stopUsingItem();
		drawing = false;
	}

	@Override
	public void cancel(String reason) {
		if (terminal.terminalResult() == null) stop(TickResult.cancelled(reason == null ? "Shooting over the cage cancelled" : reason));
		cleanup();
	}

	@Override
	public void cleanup() {
		terminal.cleanupOnce(this::put);
	}

	// ---- What the player is told ----

	/** The arrowFromHere fact for a caged crystal with no open line, or null when the high shot is off or not to be had here. */
	static String fromHere(ServerPlayer player, EndCrystal crystal) {
		Lob here = best(player, crystal);
		return here == null ? null : String.format(Locale.ROOT,
				"caged, no climb needed: from here use_ranged without aim fields shoots over the cage and lets the arrows fall through its barred top, about %d of 10 hit, each %.0f s in the air",
				Math.max(1, Math.round(here.share() * 10.0D)), here.flightTicks() / 20.0D);
	}

	/** Where to stand when no arrow from here would fall through the top. */
	static String advice(ServerPlayer player, EndCrystal crystal) {
		return String.format(Locale.ROOT,
				"It is caged; no climb is needed. Arrows stick in its side walls but fall through the barred top: stand on the ground in the open 15 to 45 blocks from its pillar (you are %.0f out) with nothing overhead, and use_ranged without aim fields shoots over the cage",
				out(player.position(), crystal));
	}

	private static double out(Vec3 from, EndCrystal crystal) {
		double dx = crystal.getX() - from.x, dz = crystal.getZ() - from.z;
		return Math.sqrt(dx * dx + dz * dz);
	}

	// ---- The shot ----

	/** The best high shot from where the player stands, or null when too few arrows would hit or something is in the way. */
	static Lob best(ServerPlayer player, EndCrystal crystal) {
		if (player.position().distanceTo(crystal.position()) < BLAST) return null;
		Vec3 bowAt = player.getEyePosition().add(0.0D, -BowBallistics.LAUNCH_DROP, 0.0D);
		List<Lob> lobs = lobs(bowAt.subtract(crystal.position()));
		for (Lob each : lobs) if (openWay(player, crystal, bowAt, each.drawTicks())) return each;
		return null;
	}

	/** Every draw that brings enough arrows down on the crystal, the surest first; {@code from} is the bow about its feet. */
	static List<Lob> lobs(Vec3 from) {
		List<Lob> lobs = new ArrayList<>();
		double range = Math.sqrt(from.x * from.x + from.z * from.z);
		for (int ticks = SOFTEST; ticks <= FULL; ticks++) {
			double speed = BowBallistics.speed(ticks), pitch = steep(speed, range, HEAD - from.y);
			if (Double.isNaN(pitch)) continue;
			double share = share(from, speed, pitch);
			if (share >= WORTH) lobs.add(new Lob(ticks, share, fall(speed, pitch, HEAD - from.y)[1]));
		}
		lobs.sort((a, b) -> Double.compare(b.share(), a.share()));
		return lobs;
	}

	/** Where to look so that an arrow of this draw comes down on the crystal, or null when it cannot reach. */
	static Vec3 aim(Vec3 eye, Vec3 crystal, int ticks) {
		double dx = crystal.x - eye.x, dz = crystal.z - eye.z, range = Math.sqrt(dx * dx + dz * dz);
		if (range < 1.0E-6D) return null;
		double pitch = steep(BowBallistics.speed(ticks), range, crystal.y + HEAD - (eye.y - BowBallistics.LAUNCH_DROP));
		if (Double.isNaN(pitch)) return null;
		double flat = Math.cos(pitch) * 8.0D;
		return new Vec3(eye.x + dx / range * flat, eye.y + Math.sin(pitch) * 8.0D, eye.z + dz / range * flat);
	}

	/** How far out, and after how many ticks, a falling arrow passes {@code rise} above the bow; null when it never gets there. */
	static double[] fall(double speed, double pitch, double rise) {
		double x = 0.0D, y = 0.0D, vx = Math.cos(pitch) * speed, vy = Math.sin(pitch) * speed;
		for (int tick = 0; tick < BowBallistics.MAX_TICKS; tick++) {
			double nextY = y + vy;
			if (vy < 0.0D && nextY <= rise) {
				if (y < rise) return null;
				double part = (y - rise) / (y - nextY);
				return new double[] {x + vx * part, tick + part};
			}
			x += vx;
			y = nextY;
			vx *= BowBallistics.DRAG;
			vy = vy * BowBallistics.DRAG - BowBallistics.GRAVITY;
		}
		return null;
	}

	/** The steep pitch whose arrow falls past {@code rise} exactly {@code range} out, or NaN when this draw is too weak. */
	static double steep(double speed, double range, double rise) {
		double high = STEEPEST;
		for (double pitch = STEEPEST; pitch >= FLATTEST; pitch -= DEGREE) {
			double[] fall = fall(speed, pitch, rise);
			if (fall == null) return Double.NaN;
			if (fall[0] < range) { high = pitch; continue; }
			double low = pitch;
			for (int step = 0; step < 30; step++) {
				double middle = (low + high) / 2.0D;
				double[] there = fall(speed, middle, rise);
				if (there != null && there[0] < range) high = middle; else low = middle;
			}
			return low;
		}
		return Double.NaN;
	}

	/** Of arrows with the bow's own scatter (Projectile.getMovementToShoot), the part that meets the crystal before a bar. */
	static double share(Vec3 from, double speed, double pitch) {
		double range = Math.sqrt(from.x * from.x + from.z * from.z);
		Vec3 aim = new Vec3(-from.x / range * Math.cos(pitch), Math.sin(pitch), -from.z / range * Math.cos(pitch));
		SplittableRandom random = new SplittableRandom(26L);
		int hits = 0;
		for (int sample = 0; sample < SAMPLES; sample++) {
			if (falls(from, new Vec3(aim.x + scatter(random), aim.y + scatter(random), aim.z + scatter(random)).scale(speed))) hits++;
		}
		return hits / (double) SAMPLES;
	}

	private static double scatter(SplittableRandom random) {
		return BowBallistics.SPREAD * (random.nextDouble() - random.nextDouble());
	}

	/** Whether an arrow from {@code from} at {@code velocity} meets the crystal at the origin before its cage or pillar. */
	static boolean falls(Vec3 from, Vec3 velocity) {
		double x = from.x, y = from.y, z = from.z, vx = velocity.x, vy = velocity.y, vz = velocity.z;
		for (int tick = 0; tick < BowBallistics.MAX_TICKS; tick++) {
			double nx = x + vx, ny = y + vy, nz = z + vz;
			if (Math.min(Math.abs(x), Math.abs(nx)) < 6.0D && Math.min(Math.abs(z), Math.abs(nz)) < 6.0D) {
				double crystalAt = meets(x, y, z, nx, ny, nz, CRYSTAL), barAt = Double.POSITIVE_INFINITY;
				for (double[] bar : CAGE) barAt = Math.min(barAt, meets(x, y, z, nx, ny, nz, bar));
				if (crystalAt <= 1.0D && crystalAt <= barAt) return true;
				if (barAt <= 1.0D) return false;
			}
			if (vy < 0.0D && ny < from.y) return false;
			x = nx;
			y = ny;
			z = nz;
			vx *= BowBallistics.DRAG;
			vy = vy * BowBallistics.DRAG - BowBallistics.GRAVITY;
			vz *= BowBallistics.DRAG;
		}
		return false;
	}

	/** How far along the step (0 to 1) it enters the box, or infinity. */
	private static double meets(double x, double y, double z, double nx, double ny, double nz, double[] box) {
		double in = 0.0D, out = 1.0D;
		for (int axis = 0; axis < 3; axis++) {
			double at = axis == 0 ? x : axis == 1 ? y : z, step = (axis == 0 ? nx : axis == 1 ? ny : nz) - at;
			if (Math.abs(step) < 1.0E-12D) {
				if (at < box[axis] || at > box[axis + 3]) return Double.POSITIVE_INFINITY;
				continue;
			}
			double a = (box[axis] - at) / step, b = (box[axis + 3] - at) / step;
			in = Math.max(in, Math.min(a, b));
			out = Math.min(out, Math.max(a, b));
			if (in > out) return Double.POSITIVE_INFINITY;
		}
		return in;
	}

	/** Whether the arrow's way up and over is free of blocks until it is at the cage. */
	private static boolean openWay(ServerPlayer player, EndCrystal crystal, Vec3 bowAt, int ticks) {
		Vec3 eye = player.getEyePosition(), aim = aim(eye, crystal.position(), ticks);
		if (aim == null) return false;
		Vec3 feet = crystal.position(), position = bowAt, velocity = aim.subtract(eye).normalize().scale(BowBallistics.speed(ticks));
		AABB cage = new AABB(feet.x - 3.0D, feet.y - 1.0D, feet.z - 3.0D, feet.x + 3.0D, feet.y + 3.5D, feet.z + 3.0D);
		for (int tick = 0; tick < BowBallistics.MAX_TICKS; tick++) {
			Vec3 next = position.add(velocity);
			BlockHitResult block = player.level().clip(new ClipContext(position, next, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, CollisionContext.empty()));
			if (block.getType() == HitResult.Type.BLOCK) return cage.contains(block.getLocation());
			if (cage.contains(next) || cage.clip(position, next).isPresent()) return true;
			if (velocity.y < 0.0D && next.y < feet.y) return false;
			position = next;
			velocity = velocity.scale(BowBallistics.DRAG).subtract(0.0D, BowBallistics.GRAVITY, 0.0D);
		}
		return false;
	}
}
