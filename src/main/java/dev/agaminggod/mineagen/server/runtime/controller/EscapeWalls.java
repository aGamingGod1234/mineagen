package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.perception.ThreatPerception;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.state.BlockState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * "Get me out of here" is not done while something that hunts the body can still reach or shoot it. The ordinary escape
 * calls dry footing with no shooter within 16 blocks safe, on a ledge with a magma cube coming too. Here the body then
 * closes itself in where it stands, as a player with blocks does, and the answer names what waits outside. Walls also
 * keep a hit from knocking it off a ledge. Switch {@code body.escapeWalls}, off.
 */
public final class EscapeWalls implements ServerController {
	private static final Logger LOGGER = LoggerFactory.getLogger(EscapeWalls.class);
	/** Ten cells close a body in; the rest is footing under walls that stand over a drop. */
	static final int BLOCKS = 14;
	static final long BUILD_MS = 20_000L;
	/** Blocks a ghast's fireball does not break, best first; else whatever the body carries most of. */
	private static final List<Item> HARD = List.of(Items.COBBLESTONE, Items.COBBLED_DEEPSLATE, Items.BLACKSTONE, Items.NETHER_BRICKS);

	private final ServerController ordinary;
	private final ServerFightUntilController.Roofing hands;
	private final long deadline;
	private ServerController walls;
	private boolean tried;
	private TickResult answered;

	EscapeWalls(ServerController ordinary, ServerFightUntilController.Roofing hands, long deadline) {
		this.ordinary = ordinary;
		this.hands = hands;
		this.deadline = deadline;
	}

	static boolean on() {
		return dev.agaminggod.mineagen.server.Switches.get("body.escapeWalls");
	}

	/** The ordinary escape; with the switch on, its "safe" is checked against what hunts the body. */
	public static ServerController around(long timeoutMs, long now, Supplier<ServerFightUntilController.Roofing> hands, ServerController ordinary) {
		return on() ? new EscapeWalls(ordinary, hands.get(), now + timeoutMs) : ordinary;
	}

	@Override
	public TickResult tick(ServerPlayer player, long now) {
		if (walls != null) return build(player, now);
		// A mob that comes to hit, or a shooter the ordinary escape does not count, leaves no second to wait in the open.
		if (!tried && onDryGround(player) && unanswered(player) && start(player, now)) return TickResult.running(0.3D);
		TickResult result = ordinary.tick(player, now);
		if (result.state() == State.RUNNING || !checks(result.reasonCode()) || !player.isAlive()) return result;
		answered = result;
		List<Mob> left = hunters(player);
		if (left.isEmpty()) return result;
		if (!tried && onDryGround(player) && start(player, now)) return TickResult.running(0.6D);
		return exposed(left, "");
	}

	/** The two endings that speak about danger; water, holes, fire and a dead body have their own. */
	static boolean checks(String code) {
		return "ESCAPED".equals(code) || "ESCAPE_EXPOSED".equals(code);
	}

	private boolean unanswered(ServerPlayer player) {
		for (Mob mob : hunters(player)) if (!ThreatPerception.isRanged(mob) || player.distanceTo(mob) > ServerEscapeController.SHOOTER_RANGE) return true;
		return false;
	}

	private static boolean onDryGround(ServerPlayer player) {
		return player.onGround() && !player.isInWater() && !player.isInLava();
	}

	private boolean start(ServerPlayer player, long now) {
		tried = true;
		String block = block(player);
		BlockPos cell = cell(player);
		if (block == null || cell == null || deadline - now < BUILD_MS / 4) {
			LOGGER.info("ESCAPE_WALLS not built at {}: {}", player.blockPosition().toShortString(), block == null ? "too few blocks" : cell == null ? "no full block under it" : "no time left");
			return false;
		}
		ordinary.cancel(player);
		List<Mob> hunting = hunters(player);
		// The nearest hunter's side is closed first: the opening is the last side to go up.
		Direction away = hunting.isEmpty() ? player.getDirection().getOpposite() : awayFrom(player.getX() - hunting.getFirst().getX(), player.getZ() - hunting.getFirst().getZ());
		walls = hands.seal(cell, away, block, Math.min(BUILD_MS, deadline - now), now);
		LOGGER.info("ESCAPE_WALLS starts at {} at health {}: {}", cell.toShortString(), health(player), names(hunting));
		return true;
	}

	static Direction awayFrom(double dx, double dz) {
		return Math.abs(dx) >= Math.abs(dz) ? dx >= 0.0D ? Direction.EAST : Direction.WEST : dz >= 0.0D ? Direction.SOUTH : Direction.NORTH;
	}

	private TickResult build(ServerPlayer player, long now) {
		TickResult result = walls.tick(player, now);
		if (result.state() == State.RUNNING) return TickResult.running(0.6D);
		walls.cancel(player);
		walls = null;
		LOGGER.info("ESCAPE_WALLS {} at {} at health {}", result.reasonCode(), player.blockPosition().toShortString(), health(player));
		if (!player.isAlive()) return result;
		List<Mob> left = hunters(player);
		if (result.state() == State.SUCCEEDED) return TickResult.succeeded("ESCAPED", "Walled in where it stood, every side and the roof closed; outside: "
				+ (left.isEmpty() ? "nothing that sees the body" : names(left)) + ". Nothing walks in or shoots in. Heal and plan here; digging a wall out opens it again. " + result.message());
		// Half a shelter and nothing after the body any more is safe enough; else the ordinary escape goes on.
		return TickResult.running(0.6D);
	}

	private TickResult exposed(List<Mob> left, String more) {
		return TickResult.failed("ESCAPE_EXPOSED", "Not safe here: " + names(left) + " after the body" + more + "; " + answered.message(), 0.5D);
	}

	/** Mobs after this body with a clear line to it, nearest first: any within the danger range, shooters farther. */
	static List<Mob> hunters(ServerPlayer player) {
		List<Mob> mobs = new ArrayList<>(player.level().getEntitiesOfClass(Mob.class, player.getBoundingBox().inflate(ThreatPerception.ESCAPE_SHOT_RANGE),
				mob -> mob.isAlive() && mob.getTarget() == player && ThreatPerception.isHostileTo(mob, player)
						&& player.distanceTo(mob) <= (ThreatPerception.isRanged(mob) ? ThreatPerception.ESCAPE_SHOT_RANGE : ThreatPerception.RANGE)
						&& mob.hasLineOfSight(player)));
		mobs.sort(Comparator.comparingDouble(player::distanceTo));
		return mobs;
	}

	/** The cell to close in: the body's own, or, with its feet over an edge, the nearest one beside it with a full floor. */
	private static BlockPos cell(ServerPlayer player) {
		BlockPos feet = ServerShelterController.feetCell(player);
		if (floor(player, feet)) return feet;
		BlockPos best = null;
		for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
			BlockPos next = feet.offset(dx, 0, dz);
			if (floor(player, next) && player.getBoundingBox().intersects(new net.minecraft.world.phys.AABB(next).inflate(0.0D, 0.1D, 0.0D))
					&& (best == null || next.distToCenterSqr(player.position()) < best.distToCenterSqr(player.position()))) best = next;
		}
		return best;
	}

	private static boolean floor(ServerPlayer player, BlockPos feet) {
		BlockState below = player.level().getBlockState(feet.below());
		return ServerShelterController.walls(below, player, feet.below());
	}

	private String block(ServerPlayer player) {
		for (Item item : HARD) if (player.getInventory().countItem(item) >= BLOCKS) return BuiltInRegistries.ITEM.getKey(item).toString();
		String most = hands.blockItem(player);
		return most != null && player.getInventory().countItem(BuiltInRegistries.ITEM.getValue(net.minecraft.resources.Identifier.parse(most))) >= BLOCKS ? most : null;
	}

	private static String names(List<Mob> mobs) {
		return mobs.stream().limit(4).map(mob -> BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType()).getPath()).toList().toString();
	}

	private static String health(ServerPlayer player) {
		return String.format(Locale.ROOT, "%.1f", player.getHealth());
	}

	@Override
	public void cancel(ServerPlayer player) {
		if (walls != null) walls.cancel(player);
		walls = null;
		ordinary.cancel(player);
	}

	@Override
	public void resumed(ServerPlayer player) {
		if (walls != null) walls.resumed(player);
		else ordinary.resumed(player);
	}
}
