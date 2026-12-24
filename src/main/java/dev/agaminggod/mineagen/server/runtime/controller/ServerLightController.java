package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import dev.agaminggod.mineagen.server.perception.ThreatPerception;
import dev.agaminggod.mineagen.server.runtime.AgentDomainException;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * light_area: "light this place up so nothing spawns" and "light the way there". Goes over a round area, or along the line
 * to a place, reads which ground it sees gets no light from any lamp, and sets torches where one takes most of the dark
 * away. A mob of the night spawns only on ground without lamp light, so it is done when no dark ground is left in sight.
 */
public final class ServerLightController implements ServerController {
	/** What the controller needs from the action executor. */
	public interface Hands {
		/** The ordinary walk that places and digs nothing; it finds the height itself. */
		ServerController walk(double x, double z, double tolerance, long timeoutMs);

		/** Where to look to put a torch on the floor of {@code at}; throws an AgentDomainException when it cannot. */
		Vec3 aim(ServerPlayer body, BlockPos at);

		/** One placement; null when the torch stands, else why not. */
		String place(ServerPlayer body, BlockPos at);
	}

	public static final int MAX_RADIUS = 24;
	public static final int MAX_WAY = 128;
	/** Half the width of a way that is lit. */
	static final int WAY_WIDTH = 5;
	static final double MAX_START_DISTANCE = 64.0D;
	/** The area is gone over in squares this wide; what lies inside one is seen from its middle. */
	static final int STEP = 8;
	static final int LOOK_ACROSS = 9;
	static final int LOOK_UP = 3;
	static final int LOOK_DOWN = 6;
	/** A torch gives 14 and loses one a block, so it still reaches this far round a corner or two. */
	static final int TORCH_REACH = 11;
	static final double ARM = 4.0D;
	static final int CANDIDATES = 48;
	static final int PLACE_TICKS = 60;
	/** Light spreads a moment after the torch stands. */
	static final int SETTLE_TICKS = 6;
	static final long WALK_MS = 20_000L;
	static final long LOOK_NANOS = 1_000_000L;

	private enum Phase { GO, LOOK, WORK, PLACE, SETTLE }

	private final Vec3 centre;
	private final int radius;
	private final boolean way;
	private final long timeoutMs;
	private final long deadline;
	private final Hands hands;

	/** Ground seen to be dark, or lit; a cell never seen is in neither. */
	private final Long2ObjectOpenHashMap<Boolean> dark = new Long2ObjectOpenHashMap<>();
	private final LongOpenHashSet refused = new LongOpenHashSet();
	private final List<Vec3> stops = new ArrayList<>();
	private Vec3 from;
	private Vec3 stop;
	private Phase phase = Phase.GO;
	private ServerController walk;
	private boolean toTorch;
	private BlockPos spot;
	private int look;
	private int glanced;
	private int ticks;
	private int placed;
	private int missed;
	private int visited;
	private float lastHealth = -1.0F;

	/** Lights the round area of {@code radius} blocks at {@code centre}, or with {@code way} the straight way from the body to it. */
	public ServerLightController(Vec3 centre, int radius, boolean way, long timeoutMs, long now, Hands hands) {
		if (radius < 1 || radius > MAX_RADIUS) throw new IllegalArgumentException("radius must be 1 to " + MAX_RADIUS);
		if (timeoutMs <= 0L) throw new IllegalArgumentException("timeoutMs must be positive");
		this.centre = Objects.requireNonNull(centre, "centre must not be null");
		this.radius = radius;
		this.way = way;
		this.timeoutMs = timeoutMs;
		this.deadline = now + timeoutMs;
		this.hands = Objects.requireNonNull(hands, "hands must not be null");
	}

	@Override
	public TickResult tick(ServerPlayer player, long now) {
		if (!player.isAlive()) return end(player, TickResult.failed("AGENT_DEAD", "the body died; " + facts(), progress()));
		if (from == null) {
			TickResult refusal = begin(player);
			if (refusal != null) return refusal;
		}
		if (now >= deadline) return end(player, TickResult.timedOut("LIGHT_TIMED_OUT", facts() + "; the " + timeoutMs / 1000L + " s ran out" + again(), progress()));
		TickResult danger = danger(player);
		if (danger != null) return danger;
		if (walk != null) return walkTick(player, now);
		return switch (phase) {
			case GO -> go(player, now);
			case LOOK -> lookRound(player);
			case WORK -> work(player, now);
			case PLACE -> place(player);
			case SETTLE -> {
				if (++ticks >= SETTLE_TICKS) {
					ticks = 0;
					readLight(player);
					// It turned all round here before the first torch; now only the ground is read again.
					look = 8;
					phase = Phase.LOOK;
				}
				yield running();
			}
		};
	}

	private TickResult begin(ServerPlayer player) {
		from = player.position();
		lastHealth = player.getHealth();
		double away = flat(from, centre);
		if (away > (way ? MAX_WAY : MAX_START_DISTANCE + radius)) {
			return end(player, TickResult.failed("LIGHT_TOO_FAR", String.format(Locale.ROOT, "that is %.0f blocks away; %s", away,
					way ? "light a way of at most " + MAX_WAY + " blocks at a time" : "travel_to it first"), 0.0D));
		}
		if (torches(player) == 0) return end(player, TickResult.failed("LIGHT_NO_TORCHES", "You carry no torches: this takes about " + guess(away), 0.0D));
		if (way) {
			int parts = Math.max(1, (int) Math.ceil(away / STEP));
			for (int part = 0; part <= parts; part++) stops.add(from.lerp(centre, (double) part / parts));
			return null;
		}
		for (int x = -radius / STEP; x <= radius / STEP; x++) {
			for (int z = -radius / STEP; z <= radius / STEP; z++) {
				Vec3 at = centre.add(x * STEP, 0.0D, z * STEP);
				if (flat(at, centre) <= radius) stops.add(at);
			}
		}
		return null;
	}

	private int guess(double away) {
		return way ? Math.max(1, (int) Math.ceil(away / TORCH_REACH)) : Math.max(1, (int) Math.ceil(Math.PI * radius * radius / (TORCH_REACH * TORCH_REACH)));
	}

	// Going round

	private TickResult go(ServerPlayer player, long now) {
		if (stops.isEmpty()) return finished(player);
		Vec3 here = player.position();
		// A way is lit from this end to that one; an area from the nearest square on.
		stop = way ? stops.getFirst() : stops.stream().min(Comparator.comparingDouble(at -> flat(at, here))).orElseThrow();
		stops.remove(stop);
		look = 0;
		phase = Phase.LOOK;
		if (flat(stop, here) > STEP / 2.0D) startWalk(player, stop, STEP / 2.0D - 1.0D, now, false);
		return running();
	}

	private void startWalk(ServerPlayer player, Vec3 to, double tolerance, long now, boolean torch) {
		toTorch = torch;
		walk = hands.walk(to.x, to.z, tolerance, Math.clamp(deadline - now, 1L, flat(to, player.position()) > 2 * STEP ? 3 * WALK_MS : WALK_MS));
	}

	private TickResult walkTick(ServerPlayer player, long now) {
		TickResult result = walk.tick(player, now);
		if (result.state() == State.RUNNING) return running();
		walk.cancel(player);
		walk = null;
		if (result.state() != State.SUCCEEDED && CarryOnRules.kind(result.reasonCode()) == CarryOnRules.Kind.MOB) {
			return end(player, TickResult.failed(result.reasonCode(), result.message() + "; " + facts() + again(), progress()));
		}
		if (toTorch) {
			if (result.state() != State.SUCCEEDED || player.getEyePosition().distanceTo(Vec3.atBottomCenterOf(spot)) > ARM + 0.6D) refuse(spot);
			ticks = 0;
			phase = refused.contains(spot.asLong()) ? Phase.WORK : Phase.PLACE;
		} else if (result.state() != State.SUCCEEDED && flat(stop, player.position()) > STEP) {
			missed++;
			phase = Phase.GO;
		}
		return running();
	}

	/** Eight ways round, looking down at the ground; then what is seen of it is read. */
	private TickResult lookRound(ServerPlayer player) {
		if (look < 8) {
			double yaw = Math.toRadians(look * 45.0D);
			Vec3 point = player.getEyePosition().add(-Math.sin(yaw) * 6.0D, -2.5D, Math.cos(yaw) * 6.0D);
			if (ServerLookController.turnToward(player, point) || ++ticks >= 12) {
				look++;
				ticks = 0;
			}
			return running();
		}
		if (!glance(player)) return running();
		phase = Phase.WORK;
		return running();
	}

	/** Reads the ground round the feet that the body has seen; true at the end of a round. */
	private boolean glance(ServerPlayer player) {
		int wide = 2 * LOOK_ACROSS + 1, high = LOOK_UP + LOOK_DOWN + 1, all = wide * wide * high;
		BlockPos feet = player.blockPosition();
		var terrain = SeenTerrain.of(player);
		long until = System.nanoTime() + LOOK_NANOS;
		for (; glanced < all; glanced++) {
			if (glanced % 16 == 0 && System.nanoTime() >= until) return false;
			BlockPos at = feet.offset(glanced % wide - LOOK_ACROSS, glanced / wide / wide - LOOK_DOWN, glanced / wide % wide - LOOK_ACROSS);
			if (!inside(at)) continue;
			BlockState under = terrain.known(at.getX(), at.getY() - 1, at.getZ()), low = terrain.known(at.getX(), at.getY(), at.getZ()), head = terrain.known(at.getX(), at.getY() + 1, at.getZ());
			if (under == null || low == null || head == null) continue;
			if (!spawnGround(player, at, under, low, head)) dark.remove(at.asLong());
			else dark.put(at.asLong(), Boolean.valueOf(player.level().getBrightness(LightLayer.BLOCK, at) == 0));
		}
		glanced = 0;
		return true;
	}

	/** The new torch shines on ground seen earlier that is no longer near. */
	private void readLight(ServerPlayer player) {
		for (var entry : dark.long2ObjectEntrySet()) {
			BlockPos at = BlockPos.of(entry.getLongKey());
			if (entry.getValue() && at.distManhattan(spot) <= 15) entry.setValue(player.level().getBrightness(LightLayer.BLOCK, at) == 0);
		}
	}

	/** Ground a mob of the night can appear on. */
	private static boolean spawnGround(ServerPlayer player, BlockPos at, BlockState under, BlockState low, BlockState head) {
		return under.isFaceSturdy(player.level(), at.below(), Direction.UP) && !under.is(BlockTags.LEAVES) && low.getFluidState().isEmpty() && head.getFluidState().isEmpty()
				&& low.getCollisionShape(player.level(), at).isEmpty() && head.getCollisionShape(player.level(), at.above()).isEmpty();
	}

	private boolean inside(BlockPos at) {
		Vec3 cell = Vec3.atBottomCenterOf(at);
		if (!way) return flat(cell, centre) <= radius;
		double x = centre.x - from.x, z = centre.z - from.z, long2 = x * x + z * z;
		double along = long2 < 1.0E-6D ? 0.0D : Math.clamp(((cell.x - from.x) * x + (cell.z - from.z) * z) / long2, 0.0D, 1.0D);
		return Math.hypot(cell.x - from.x - along * x, cell.z - from.z - along * z) <= WAY_WIDTH;
	}

	// Torches

	private TickResult work(ServerPlayer player, long now) {
		List<BlockPos> left = darkCells();
		if (left.isEmpty()) {
			visited++;
			phase = Phase.GO;
			return running();
		}
		if (torches(player) == 0) {
			return end(player, TickResult.failed("LIGHT_NO_TORCHES", facts() + "; the torches ran out with " + left.size() + " dark spots in sight and " + stops.size() + " parts not looked at" + again(), progress()));
		}
		List<BlockPos> able = left.stream().filter(at -> free(player, at)).toList();
		if (able.isEmpty()) {
			left.forEach(this::refuse);
			return running();
		}
		int every = Math.max(1, able.size() / CANDIDATES);
		BlockPos best = null;
		double most = Double.NEGATIVE_INFINITY;
		for (int i = 0; i < able.size(); i += every) {
			BlockPos at = able.get(i);
			double worth = left.stream().filter(cell -> cell.distManhattan(at) <= TORCH_REACH).count() - 0.5D * flat(Vec3.atBottomCenterOf(at), player.position());
			if (worth > most) { most = worth; best = at; }
		}
		spot = best;
		ticks = 0;
		phase = Phase.PLACE;
		if (player.getEyePosition().distanceTo(Vec3.atBottomCenterOf(spot)) > ARM) startWalk(player, Vec3.atBottomCenterOf(spot), 1.8D, now, true);
		return running();
	}

	private List<BlockPos> darkCells() {
		List<BlockPos> out = new ArrayList<>();
		for (var entry : dark.long2ObjectEntrySet()) if (entry.getValue() && !refused.contains(entry.getLongKey())) out.add(BlockPos.of(entry.getLongKey()));
		out.sort(Comparator.<BlockPos>comparingInt(BlockPos::getX).thenComparingInt(BlockPos::getZ).thenComparingInt(BlockPos::getY));
		return out;
	}

	/** Air to put it in, and not in a doorway. */
	private static boolean free(ServerPlayer player, BlockPos at) {
		var terrain = SeenTerrain.of(player);
		BlockState here = terrain.known(at.getX(), at.getY(), at.getZ());
		// What it saw a while ago is looked at again from near by.
		if (here != null && !here.canBeReplaced()) return false;
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockState beside = terrain.known(at.getX() + side.getStepX(), at.getY(), at.getZ() + side.getStepZ());
			if (beside != null && beside.getBlock() instanceof DoorBlock) return false;
		}
		return true;
	}

	private TickResult place(ServerPlayer player) {
		if (++ticks > PLACE_TICKS) {
			refuse(spot);
			ticks = 0;
			phase = Phase.WORK;
			return running();
		}
		Vec3 aim;
		try { aim = hands.aim(player, spot); }
		catch (AgentDomainException blocked) { aim = null; }
		if (!ServerLookController.turnToward(player, aim != null ? aim : Vec3.atBottomCenterOf(spot)) || aim == null) return running();
		String why;
		try { why = hands.place(player, spot); }
		catch (AgentDomainException refusal) { why = refusal.getMessage(); }
		if (why != null) return running();
		placed++;
		ticks = 0;
		phase = Phase.SETTLE;
		return running();
	}

	/** No torch goes there: nor is the ground right beside it tried. */
	private void refuse(BlockPos at) {
		for (BlockPos cell : BlockPos.betweenClosed(at.offset(-1, -1, -1), at.offset(1, 1, 1))) if (dark.containsKey(cell.asLong())) refused.add(cell.asLong());
		refused.add(at.asLong());
	}

	private static int torches(ServerPlayer player) {
		return ServerBuildController.carried(player, "minecraft:torch");
	}

	// Ends

	private TickResult finished(ServerPlayer player) {
		long left = dark.long2ObjectEntrySet().stream().filter(entry -> entry.getValue()).count();
		if (visited == 0) return end(player, TickResult.failed("LIGHT_NOTHING_DONE", "No part of it could be walked to; " + facts(), progress()));
		return end(player, TickResult.succeeded(left == 0L && missed == 0 ? "LIT" : "LIT_PARTLY", facts()));
	}

	private TickResult danger(ServerPlayer player) {
		float health = player.getHealth(), lost = lastHealth - health;
		lastHealth = health;
		if (lost > 0.01F) {
			String source = player.getLastDamageSource() == null ? "unknown" : player.getLastDamageSource().getMsgId();
			if (!source.equals("fall") || lost > ServerClearController.SMALL_FALL || health < ThreatPerception.DIG_LOW_HEALTH) {
				return end(player, TickResult.failed("DAMAGE_TAKEN", String.format(Locale.ROOT, "took %.1f damage (%s), health %.1f; %s", lost, source, health, facts()) + again(), progress()));
			}
		}
		if (walk != null || player.tickCount % 5 != 0) return null;
		double range = ThreatPerception.BUILD_MOB_RANGE;
		Mob nearest = player.level().getEntitiesOfClass(Mob.class, player.getBoundingBox().inflate(range),
						mob -> player.distanceTo(mob) <= range && ThreatPerception.isSensedThreat(player, mob))
				.stream().min(Comparator.comparingDouble(player::distanceTo)).orElse(null);
		return nearest == null ? null : end(player, TickResult.failed("HOSTILE_NEAR", String.format(Locale.ROOT, "%s %s %.1f blocks away; %s",
				BuiltInRegistries.ENTITY_TYPE.getKey(nearest.getType()), nearest.getUUID(), player.distanceTo(nearest), facts()) + again(), progress()));
	}

	private String facts() {
		long left = dark.long2ObjectEntrySet().stream().filter(entry -> entry.getValue()).count();
		return "Set " + placed + (placed == 1 ? " torch" : " torches") + "; " + (left == 0L ? "no dark ground left in what you saw" : left + " dark spots left where no torch would go")
				+ (missed == 0 ? "" : "; " + missed + " parts you could not walk to");
	}

	private static String again() {
		return "; the same order goes on where it stopped";
	}

	private static double flat(Vec3 a, Vec3 b) {
		return Math.hypot(a.x - b.x, a.z - b.z);
	}

	private double progress() {
		int all = visited + missed + stops.size() + 1;
		return Math.min(0.99D, (visited + missed) / (double) all);
	}

	private TickResult running() {
		return TickResult.running(progress());
	}

	private TickResult end(ServerPlayer player, TickResult result) {
		cancel(player);
		return result;
	}

	@Override
	public void cancel(ServerPlayer player) {
		if (walk != null) walk.cancel(player);
		walk = null;
	}

	@Override
	public void resumed(ServerPlayer player) {
		if (walk != null) walk.resumed(player);
	}
}
