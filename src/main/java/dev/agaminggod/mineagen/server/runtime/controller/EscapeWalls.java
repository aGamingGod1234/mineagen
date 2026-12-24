package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.WorldMemory;
import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import dev.agaminggod.mineagen.server.perception.ThreatPerception;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * "Get me out of here" is not done while something that hunts the body can still reach or shoot it. The ordinary escape
 * calls dry footing with no shooter within 16 blocks safe, on a ledge with a magma cube coming too. Two parts, each with
 * its own switch, both off: {@code body.escapeWalls} closes the body in where it stands, as a player with blocks does
 * (walls also keep a hit from knocking it off a ledge); {@code body.escapeHonest} answers "not safe" and names the mobs
 * when they are still after the body at the end.
 */
public final class EscapeWalls implements ServerController {
	private static final Logger LOGGER = LoggerFactory.getLogger(EscapeWalls.class);
	static final long BUILD_MS = 20_000L;
	/** A shove off the spot, or a hole found at the end, allows one more try. */
	private static final int TRIES = 2;
	/** A shove of a block is walked back, as the shelter does. */
	private static final double OFF_SPOT = 1.5D;
	/** Blocks a ghast's fireball does not break, best first; else whatever the body carries most of. */
	private static final List<Item> HARD = List.of(Items.COBBLESTONE, Items.COBBLED_DEEPSLATE, Items.BLACKSTONE, Items.NETHER_BRICKS);
	/** Blocks a body without a pickaxe digs out of again by hand. */
	private static final List<Item> BY_HAND = List.of(Items.DIRT, Items.COARSE_DIRT, Items.SOUL_SOIL, Items.NETHERRACK);
	/** Looks down at unseen ground beside the body, all of an order together. */
	private static final int GLANCES = 12;
	/** How long the ordinary escape may look for cover from a near shooter before the walls go up. */
	private static final long COVER_MS = 3_000L;
	private static final int WAITS = 6, WAIT_TICKS = 8;
	/** Spots left behind while building that do not cost a try. */
	private static final int MOVES = 3;
	private static final String NO_BLOCKS = "too few blocks of one kind that it could dig out of again";
	/** The game tick a body last worked on closing itself in, and whether it was at it or let a mob out of the way. */
	private record Work(long tick, boolean placing) { }
	private static final Map<ServerPlayer, Work> BUILDING = WorldMemory.perBody();

	private final ServerController ordinary;
	private final ServerFightUntilController.Roofing hands;
	private final long deadline;
	private final boolean builds, honest;
	private ServerController walls, sealer;
	private BlockPos center;
	private int tries = TRIES;
	private final Set<BlockPos> glanced = new HashSet<>();
	private BlockPos glance;
	private int glanceHeld, glanceTicks, glances;
	/** When a near shooter was first in sight. */
	private long shotAt;
	/** The ordinary escape's last answer, kept while the body looks down before the walls. */
	private TickResult ended;
	/** The body looked down since that answer: it is asked again before it is given. */
	private boolean looked;
	private String material;
	private Direction closing;
	private int pause, waits, worked, moves;
	/** Why no walls stand, for the answer and the log; and the mobs that were after the body when they went up. */
	private String why = "", outside = "";

	EscapeWalls(ServerController ordinary, ServerFightUntilController.Roofing hands, long deadline, boolean builds, boolean honest) {
		this.ordinary = ordinary;
		this.hands = hands;
		this.deadline = deadline;
		this.builds = builds;
		this.honest = honest;
	}

	static boolean builds() {
		return dev.agaminggod.mineagen.server.Switches.get("body.escapeWalls");
	}

	static boolean honest() {
		return dev.agaminggod.mineagen.server.Switches.get("body.escapeHonest");
	}

	/** The ordinary escape itself while both switches are off. */
	public static ServerController around(long timeoutMs, long now, Supplier<ServerFightUntilController.Roofing> hands, ServerController ordinary) {
		boolean builds = builds(), honest = honest();
		return builds || honest ? new EscapeWalls(ordinary, builds ? hands.get() : null, now + timeoutMs, builds, honest) : ordinary;
	}

	/** The controller moving the body now: the walls while they go up put out fire themselves, as every shelter does. */
	static ServerController acting(ServerController controller) {
		return !(controller instanceof EscapeWalls escape) ? controller : escape.walls != null || escape.pause > 0 ? escape.sealer : escape.ordinary;
	}

	/**
	 * True while this body closes itself in: the rules that back off wait then, or they pull it out of a half built box. A
	 * creeper this near ends that; its blast opens the box.
	 */
	public static boolean building(ServerPlayer player) {
		Work work = BUILDING.get(player);
		return work != null && Math.abs(player.level().getGameTime() - work.tick()) <= 2L && player.level().getEntitiesOfClass(Creeper.class,
				player.getBoundingBox().inflate(ThreatPerception.ORDER_CREEPER_ROOM), creeper -> creeper.isAlive() && creeper.getTarget() == player).isEmpty();
	}

	/** True while blocks go in: the rules that fight, dodge or raise the shield wait too. A mob in a wall's place is fought. */
	public static boolean placing(ServerPlayer player) {
		return building(player) && BUILDING.get(player).placing();
	}

	private static void working(ServerPlayer player, boolean placing) {
		BUILDING.put(player, new Work(player.level().getGameTime(), placing));
	}

	@Override
	public TickResult tick(ServerPlayer player, long now) {
		if (walls != null || pause > 0) return build(player, now);
		if (glance != null) {
			// With a mob on it the body may fight instead: a look closes nothing.
			if (!touched(player)) working(player, true);
			// Once on it, the view is held 3 ticks; the cells round the body are asked for then, or they are not remembered.
			boolean aligned = ServerLookController.turnToward(player, Vec3.atCenterOf(glance).add(0.0D, 0.5D, 0.0D));
			seeRound(player);
			if (aligned && ++glanceHeld >= 3 || ++glanceTicks > 20) {
				glance = null;
				looked = true;
			}
			return TickResult.running(0.2D);
		}
		if (ended == null) {
			// A mob that comes to hit, or a shooter cover did not shake off, leaves no second to wait in the open.
			if (builds && tries > 0 && unanswered(player, now) && start(player, now)) return TickResult.running(0.3D);
			TickResult result = ordinary.tick(player, now);
			if (result.state() == State.RUNNING || !checks(result.reasonCode()) || !player.isAlive()) return result;
			ended = result;
			looked = false;
		}
		List<Mob> left = hunters(player);
		if (!left.isEmpty() && builds && tries > 0 && start(player, now)) return TickResult.running(0.6D);
		TickResult result = ended;
		ended = null;
		// That look took up to a second, and the danger may have changed.
		if (looked) return TickResult.running(0.6D);
		return left.isEmpty() || !honest ? result : exposed(left, result.state() == State.SUCCEEDED ? "" : result.message());
	}

	/** The endings that speak about danger; water, holes, fire and a dead body have their own. */
	static boolean checks(String code) {
		return "ESCAPED".equals(code) || "ESCAPE_EXPOSED".equals(code) || "ESCAPE_TIMEOUT".equals(code);
	}

	private boolean unanswered(ServerPlayer player, long now) {
		List<Mob> hunting = hunters(player);
		if (shotAt == 0L && !hunting.isEmpty()) shotAt = now;
		for (Mob mob : hunting) if (now - shotAt > COVER_MS || !ThreatPerception.isRanged(mob) || player.distanceTo(mob) > ServerEscapeController.SHOOTER_RANGE) return true;
		return false;
	}

	/** True when it has the body: the walls went up, or it looks down first at ground it has not seen. */
	private boolean start(ServerPlayer player, long now) {
		List<Mob> hunting = hunters(player);
		BlockPos cell = null;
		String block = null, no = null;
		int least = least(BlockPos.containing(player.getX(), player.getY() + 0.2D, player.getZ()), seen(player));
		if (!player.onGround() || player.isInWater() || player.isInLava()) no = "not on dry ground";
		else if (!HazardExits.fireResistant(player) && (player.isOnFire() || HazardExits.contact(player) != null)) no = "burning or on hot ground";
		// Its blast opens the box: the creeper rules step back from it.
		else if (hunting.stream().anyMatch(mob -> mob instanceof Creeper)) no = "a creeper comes";
		else if (deadline - now < BUILD_MS / 4) no = "no time left";
		else if (least < 0) no = "no spot here whose sides can be closed";
		else if (block(player, Math.max(1, least)) == null) no = NO_BLOCKS + " (" + least + " or more needed)";
		else if (glanceDown(player)) return true;
		else if ((cell = cell(player)) == null) no = "no spot here whose sides can be closed";
		else if (occupied(player, cell)) no = "a mob stands where a wall goes";
		else if ((block = block(player, blocks(cell, seen(player)))) == null) no = NO_BLOCKS + " (" + blocks(cell, seen(player)) + " needed)";
		if (no != null) {
			if (!no.equals(why)) LOGGER.info("ESCAPE_WALLS not built at {}: {}", player.blockPosition().toShortString(), no);
			why = no;
			return false;
		}
		tries--;
		why = "";
		ended = null;
		waits = worked = 0;
		material = block;
		closing = away(player, hunting);
		rest(player);
		center = cell;
		outside = names(hunting);
		seal(now);
		LOGGER.info("ESCAPE_WALLS starts at {} at health {}: {}", cell.toShortString(), health(player), outside);
		return true;
	}

	/** The ordinary escape stands aside: a move cut short here is not a move that failed. */
	private void rest(ServerPlayer player) {
		ordinary.resumed(player);
		ordinary.cancel(player);
	}

	/** One time limit for a build, the waits for a mob in the way included. */
	private void seal(long now) {
		sealer = walls = hands.seal(center, closing, material, Math.max(1L, Math.min(BUILD_MS - worked * 50L, deadline - now)), now);
	}

	/** True when something moved the body well off the spot: it looks again from where it stands instead of walking back to the mob. */
	private boolean left(ServerPlayer player) {
		if (walls == null && pause == 0 || Math.max(Math.abs(player.getX() - center.getX() - 0.5D), Math.abs(player.getZ() - center.getZ() - 0.5D)) <= OFF_SPOT) return false;
		if (walls != null) walls.cancel(player);
		walls = null;
		pause = 0;
		// Not this build's fault: the try is given back, a few times.
		if (moves++ < MOVES) tries = Math.min(TRIES, tries + 1);
		why = "moved off the spot while they went up";
		LOGGER.info("ESCAPE_WALLS moved off {} to {} at health {}", center.toShortString(), player.blockPosition().toShortString(), health(player));
		return true;
	}

	/** The nearest hunter's side is closed first: the opening is the last side to go up. */
	private static Direction away(ServerPlayer player, List<Mob> hunting) {
		return hunting.isEmpty() ? player.getDirection().getOpposite() : awayFrom(player.getX() - hunting.getFirst().getX(), player.getZ() - hunting.getFirst().getZ());
	}

	static Direction awayFrom(double dx, double dz) {
		return Math.abs(dx) >= Math.abs(dz) ? dx >= 0.0D ? Direction.EAST : Direction.WEST : dz >= 0.0D ? Direction.SOUTH : Direction.NORTH;
	}

	private TickResult build(ServerPlayer player, long now) {
		glanced.clear();
		if (left(player)) return TickResult.running(0.5D);
		worked++;
		working(player, pause == 0);
		if (pause > 0) {
			if (--pause == 0) seal(now);
			return TickResult.running(0.5D);
		}
		TickResult result = walls.tick(player, now);
		if (result.state() == State.RUNNING) return TickResult.running(0.6D);
		walls.cancel(player);
		walls = null;
		// A cube hops through a wall's place and on, or is fought off it: what stands stays, and the rest goes up after.
		if (result.state() != State.SUCCEEDED && player.isAlive() && result.message().contains(ServerShelterController.IN_THE_WAY)
				&& waits++ < WAITS && worked * 50L < BUILD_MS && now < deadline) {
			pause = WAIT_TICKS;
			working(player, false);
			return TickResult.running(0.5D);
		}
		boolean closed = result.state() == State.SUCCEEDED && closed(player, center);
		LOGGER.info("ESCAPE_WALLS {} {} at {} at health {}", result.reasonCode(), closed ? "closed" : "open", player.blockPosition().toShortString(), health(player));
		if (!player.isAlive()) return result;
		if (closed) {
			boolean resistant = HazardExits.fireResistant(player);
			TickResult footing = ServerEscapeController.footingResult(player.isOnFire(), HazardExits.contact(player) != null, resistant, ", walled in on every side");
			return footing.state() != State.SUCCEEDED ? footing : TickResult.succeeded("ESCAPED", "Walled in where it stood, every side and the roof closed. After the body when the walls went up: "
					+ outside + ". Heal and plan here; digging a wall out opens it again. " + result.message());
		}
		why = result.state() == State.SUCCEEDED ? "a wall was broken or a mob is inside" : "building them failed, " + result.message();
		// Only a shove or a hole is worth the same work again; a cell that would not close stays open the second time.
		if (result.state() != State.SUCCEEDED && !"SHELTER_DISPLACED".equals(result.reasonCode())) tries = 0;
		// The ordinary escape goes on: it may still find cover, and its last answer is checked again.
		return TickResult.running(0.6D);
	}

	private TickResult exposed(List<Mob> left, String more) {
		return TickResult.failed("ESCAPE_EXPOSED", "Not safe here: " + names(left) + " after the body with a clear line to it"
				+ (why.isEmpty() ? "" : "; no walls: " + why) + (more.isEmpty() ? "" : "; " + more), 0.5D);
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

	/** The nearest cell to close in, the body's own or one beside it: room to stand, a full cool floor, four sides that can be closed. */
	private static BlockPos cell(ServerPlayer player) {
		// Soul sand and mud hold the feet a little inside the floor block.
		BlockPos feet = BlockPos.containing(player.getX(), player.getY() + 0.2D, player.getZ());
		Function<BlockPos, ServerShelterController.Seen> seen = seen(player);
		BlockPos best = null;
		for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
			BlockPos next = feet.offset(dx, 0, dz);
			if ((best == null || next.distToCenterSqr(player.position()) < best.distToCenterSqr(player.position()))
					&& room(player, next, false) && room(player, next.above(), true) && floor(player, next) && blocks(next, seen) >= 0) best = next;
		}
		return best;
	}

	/** Looking along a bridge the body does not see the ground beside it; a player glances down before putting a block there. */
	private boolean glanceDown(ServerPlayer player) {
		if (glances >= GLANCES) return false;
		BlockPos feet = BlockPos.containing(player.getX(), player.getY() + 0.2D, player.getZ());
		Function<BlockPos, ServerShelterController.Seen> seen = seen(player);
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockPos low = feet.relative(side), ground = low.below();
			if (seen.apply(low) == ServerShelterController.Seen.SOLID || seen.apply(ground) != ServerShelterController.Seen.UNKNOWN || !glanced.add(ground)) continue;
			glances++;
			rest(player);
			glance = ground;
			glanceHeld = glanceTicks = 0;
			return true;
		}
		return false;
	}

	private static boolean touched(ServerPlayer player) {
		return !player.level().getEntitiesOfClass(Mob.class, player.getBoundingBox().inflate(1.0D), mob -> mob.isAlive() && mob.getTarget() == player).isEmpty();
	}

	/** The fewest blocks any spot here could take if all the unseen ground were solid; -1 when none can be closed even then. */
	static int least(BlockPos feet, Function<BlockPos, ServerShelterController.Seen> seen) {
		int least = -1;
		for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
			int blocks = blocks(feet.offset(dx, 0, dz), at -> {
				ServerShelterController.Seen known = seen.apply(at);
				return known == ServerShelterController.Seen.UNKNOWN ? ServerShelterController.Seen.SOLID : known;
			});
			if (blocks >= 0 && (least < 0 || blocks < least)) least = blocks;
		}
		return least;
	}

	/** Ground and room within two blocks, remembered only when asked for while in view. */
	private static void seeRound(ServerPlayer player) {
		BlockPos feet = player.blockPosition();
		for (int dx = -2; dx <= 2; dx++) for (int dz = -2; dz <= 2; dz++) for (int dy = -3; dy <= 1; dy++) known(player, feet.offset(dx, dy, dz));
	}

	private static BlockState known(ServerPlayer player, BlockPos at) {
		return SeenTerrain.of(player).known(at.getX(), at.getY(), at.getZ());
	}

	/** Room at head height may be {@code unseen} after a look down; the walk into the cell checks it again. */
	private static boolean room(ServerPlayer player, BlockPos at, boolean unseen) {
		// The body fills its own cell: felt, not seen.
		BlockState state = player.getBoundingBox().intersects(new AABB(at)) ? player.level().getBlockState(at) : known(player, at);
		return state == null ? unseen : state.getFluidState().isEmpty() && state.getCollisionShape(player.level(), at).isEmpty();
	}

	private static boolean floor(ServerPlayer player, BlockPos cell) {
		BlockPos at = cell.below();
		BlockState below = player.getBoundingBox().inflate(0.0D, 0.1D, 0.0D).intersects(new AABB(at)) ? player.level().getBlockState(at) : known(player, at);
		return below != null && !HazardExits.hotFloor(below) && ServerShelterController.walls(below, player, at);
	}

	private static Function<BlockPos, ServerShelterController.Seen> seen(ServerPlayer player) {
		return at -> {
			BlockState state = known(player, at);
			return state == null ? ServerShelterController.Seen.UNKNOWN : ServerShelterController.walls(state, player, at) ? ServerShelterController.Seen.SOLID
					: state.canBeReplaced() ? ServerShelterController.Seen.OPEN : ServerShelterController.Seen.OTHER;
		};
	}

	/** Blocks it takes to close the body in at {@code cell}, footing over a drop included; -1 when a side has nothing to stand on, or nobody looked. */
	static int blocks(BlockPos cell, Function<BlockPos, ServerShelterController.Seen> seen) {
		int blocks = 0;
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockPos low = cell.relative(side);
			if (seen.apply(low) != ServerShelterController.Seen.SOLID) {
				blocks++;
				ServerShelterController.Seen ground = seen.apply(low.below());
				if (ground == ServerShelterController.Seen.UNKNOWN) return -1;
				if (ground == ServerShelterController.Seen.OPEN) {
					List<ServerShelterController.Cell> footing = ServerShelterController.support(cell, low, seen);
					if (footing.isEmpty()) return -1;
					if (!footing.getLast().at().equals(low)) blocks += footing.size();
				}
			}
			if (seen.apply(low.above()) != ServerShelterController.Seen.SOLID) blocks++;
		}
		// The roof, and the block over a wall that it is placed against.
		return seen.apply(cell.above(2)) == ServerShelterController.Seen.SOLID ? blocks : blocks + 2;
	}

	/** The walls as they stand now, not as they were placed: a blast may have opened one, a small cube may be inside. */
	private static boolean closed(ServerPlayer player, BlockPos cell) {
		for (Direction side : Direction.Plane.HORIZONTAL) for (int y = 0; y < 2; y++) if (!wall(player, cell.relative(side).above(y))) return false;
		return wall(player, cell.above(2)) && player.level().getEntitiesOfClass(Mob.class, new AABB(cell).expandTowards(0.0D, 1.0D, 0.0D),
				mob -> mob.isAlive() && ThreatPerception.isHostileTo(mob, player)).isEmpty();
	}

	private static boolean wall(ServerPlayer player, BlockPos at) {
		return ServerShelterController.walls(player.level().getBlockState(at), player, at);
	}

	private static boolean occupied(ServerPlayer player, BlockPos cell) {
		for (Direction side : Direction.Plane.HORIZONTAL) if (!player.level().getEntitiesOfClass(LivingEntity.class,
				new AABB(cell.relative(side)).expandTowards(0.0D, 1.0D, 0.0D), mob -> mob != player && mob.isAlive()).isEmpty()) return true;
		return false;
	}

	private String block(ServerPlayer player, int needed) {
		for (Item item : HARD) if (carries(player, item, needed) && digsOut(player, item)) return BuiltInRegistries.ITEM.getKey(item).toString();
		String most = hands.blockItem(player);
		if (most != null) {
			Item item = BuiltInRegistries.ITEM.getValue(net.minecraft.resources.Identifier.parse(most));
			if (carries(player, item, needed) && digsOut(player, item)) return most;
		}
		for (Item item : BY_HAND) if (carries(player, item, needed) && digsOut(player, item)) return BuiltInRegistries.ITEM.getKey(item).toString();
		return null;
	}

	private static boolean carries(ServerPlayer player, Item item, int needed) {
		return player.getInventory().countItem(item) >= needed;
	}

	/** Whether a walk could open a wall of this block again: a box without a way out is a trap. */
	private static boolean digsOut(ServerPlayer player, Item item) {
		// The walk digs one column of netherrack by hand, in the Nether only.
		if (item == Items.NETHERRACK && player.level().dimension() == Level.NETHER && ServerTravelController.handPassageEnabled()) return true;
		return item instanceof BlockItem block && TravelBuilder.toolRefusal(player, block.getBlock().defaultBlockState()) == null;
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
		pause = 0;
		BUILDING.remove(player);
		ordinary.cancel(player);
	}

	@Override
	public void resumed(ServerPlayer player) {
		left(player);
		// A rule had the body: what was seen and answered before that is looked at again.
		glance = null;
		ended = null;
		glanced.clear();
		if (walls != null) walls.resumed(player);
		else ordinary.resumed(player);
	}
}
