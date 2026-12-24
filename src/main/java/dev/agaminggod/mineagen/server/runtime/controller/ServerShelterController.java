package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputStates;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/** A model-selected enclosure, built with visible vanilla clicks. Never selects a fight or a site. */
public final class ServerShelterController implements ServerController {
	public interface Environment {
		Vec3 aim(ServerPlayer body, BlockPos at, Direction face);
		String place(ServerPlayer body, BlockPos at, Direction face);
		ServerController clear(ServerPlayer body, BlockPos at, boolean sneak, long timeoutMs);
		/** Lays a block from beside or over the edge, with the shelter's own keys; null when these hands cannot. */
		default ServerController lay(BlockPos at, Direction face, long until, java.util.function.Consumer<AgentInputState> press, Runnable let) { return null; }
	}

	public record Cell(BlockPos at, Direction face, boolean jump) { }

	/** Four boundary faces enclose a one-cell interior; outer diagonal cells do not add a boundary. */
	public static List<Cell> plan(BlockPos center, Direction opening, boolean roof) {
		return plan(center, opening, roof, true);
	}

	/** Without the sill the opening is a two-high doorway (fight_until roof:true adds a lintel over it from outside). */
	public static List<Cell> plan(BlockPos center, Direction opening, boolean roof, boolean sill) {
		if (opening == null || opening.getAxis() == Direction.Axis.Y) throw new IllegalArgumentException("Opening must be horizontal");
		List<Cell> cells = new ArrayList<>();
		for (Direction side : new Direction[] {opening.getOpposite(), opening.getCounterClockWise(), opening.getClockWise()})
			for (int y=0;y<2;y++) cells.add(new Cell(center.relative(side).above(y), Direction.UP, false));
		if (sill) cells.add(new Cell(center.relative(opening), Direction.UP, false));
		if (roof) {
			cells.add(new Cell(center.relative(opening.getOpposite()).above(2), Direction.UP, true));
			cells.add(new Cell(center.above(2), opening, false));
		}
		return List.copyOf(cells);
	}

	/** What the body has seen at a cell: a full block, replaceable space, something else, or nothing yet. */
	public enum Seen { SOLID, OPEN, OTHER, UNKNOWN }

	/** Support under a wall cell over open space, as a player pillars up: up to two blocks below, or one seen side face. */
	public static List<Cell> support(BlockPos center, BlockPos at, java.util.function.Function<BlockPos, Seen> seen) {
		BlockPos below = at.below();
		if (seen.apply(below) != Seen.OPEN) return List.of();
		Seen two = seen.apply(below.below());
		if (two == Seen.SOLID) return List.of(new Cell(below, Direction.UP, false));
		if (two == Seen.OPEN && seen.apply(below.below(2)) == Seen.SOLID)
			return List.of(new Cell(below.below(), Direction.UP, false), new Cell(below, Direction.UP, false));
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockPos next = at.relative(side);
			if (!next.equals(center) && seen.apply(next) == Seen.SOLID) return List.of(new Cell(at, side.getOpposite(), false));
		}
		return List.of();
	}

	private BlockPos center;
	private final Direction opening;
	private final List<Cell> cells;
	private ShelterHere here;
	private final long deadline;
	private final Environment environment;
	private final CombatInputLease input = new CombatInputLease();
	private ServerNavigationController approach;
	private boolean building, checkedCeiling, crouched, sealed;
	private int index, placed, cleared, supports, cellTicks, clearAimTicks;
	private final java.util.Set<BlockPos> supportChecked = new java.util.HashSet<>();
	private BlockPos clearingAt;
	private ServerController clearing;
	private String refusal = "Support not yet visible";

	public ServerShelterController(BlockPos center, Direction opening, boolean roof, long timeoutMs, long now, Environment environment) {
		this(center, opening, roof, true, timeoutMs, now, environment);
	}

	public ServerShelterController(BlockPos center, Direction opening, boolean roof, boolean sill, long timeoutMs, long now, Environment environment) {
		this(center, opening, plan(center, opening, roof, sill), timeoutMs, now, environment);
	}

	private ServerShelterController(BlockPos center, Direction opening, List<Cell> cells, long timeoutMs, long now, Environment environment) {
		this.center = center;
		this.opening = opening;
		this.cells = new ArrayList<>(cells);
		this.deadline = now + timeoutMs;
		this.environment = environment;
	}

	static List<Cell> turnWalls(BlockPos center, Direction fromCell, Direction mouth) {
		BlockPos front = center.relative(fromCell), side = center.relative(mouth.getOpposite());
		return List.of(new Cell(front, Direction.UP, false), new Cell(front.above(), Direction.UP, false),
				new Cell(side, Direction.UP, false), new Cell(side.above(), Direction.UP, false));
	}

	/** Adds two walls to the roofed doorway so the entrance turns a corner before reaching the cell. */
	public static ServerShelterController turn(BlockPos doorway, Direction fromCell, Direction mouth, long timeoutMs, long now, Environment environment) {
		return new ServerShelterController(doorway, mouth, turnWalls(doorway, fromCell, mouth), timeoutMs, now, environment);
	}

	/** A side, roof or floor that keeps mobs out: a full block, or mud under rest.softGround (2 pixels low, yet no mob walks through it). */
	static boolean walls(BlockState state, ServerPlayer player, BlockPos at) {
		return state.isCollisionShapeFullBlock(player.level(), at) || ServerRestController.softGround && state.is(net.minecraft.world.level.block.Blocks.MUD);
	}

	/** The cell the feet stand in; on mud (rest.softGround) the feet sit 2 pixels into the block below. */
	static BlockPos feetCell(ServerPlayer player) {
		return ServerRestController.softGround ? BlockPos.containing(player.getX(), player.getY() + 0.2D, player.getZ()) : player.blockPosition();
	}

	/** Not yet at the interior's centre; under rest.softGround a floor 2 pixels low still counts as arrived. */
	static boolean offCentre(ServerPlayer player, Vec3 target) {
		if (!ServerRestController.softGround) return player.position().distanceToSqr(target) > 0.04D;
		double dx = player.getX() - target.x, dz = player.getZ() - target.z;
		return dx * dx + dz * dz > 0.04D || Math.abs(player.getY() - target.y) >= 0.2D;
	}

	/** Also closes the window over the sill: walled in to wait out a night or a crowd, leaving means digging a wall out. */
	public ServerShelterController sealed() {
		if (!sealed) cells.add(new Cell(center.relative(opening).above(), Direction.UP, false));
		sealed = true;
		return this;
	}

	/** An order of the AI's own: walls that cannot stand where it asked go up where the body is (build.shelterHere). */
	public ServerShelterController here() {
		here = ShelterHere.of();
		return this;
	}

	/** The walls go round the nearest cell the body can stand in, once; false when there is none within a step or two. */
	private boolean moved(ServerPlayer player) {
		if (here == null || here.asked != null || index > 0 || placed > 0 || !player.onGround()) return false;
		var seen = SeenTerrain.of(player);
		var body = player.getBoundingBox();
		BlockPos cell = ShelterHere.cell(center, player.getX(), player.getY(), player.getZ(), at -> {
			BlockState state = seen.known(at.getX(), at.getY(), at.getZ());
			// What the feet touch is felt, not seen.
			if (state == null && body.move(0.0D, -0.2D, 0.0D).intersects(new net.minecraft.world.phys.AABB(at))) state = player.level().getBlockState(at);
			return state != null && walls(state, player, at) && !state.is(net.minecraft.world.level.block.Blocks.MAGMA_BLOCK);
		}, at -> {
			if (body.intersects(new net.minecraft.world.phys.AABB(at))) return true;
			BlockState state = seen.known(at.getX(), at.getY(), at.getZ());
			return state != null && state.getCollisionShape(player.level(), at).isEmpty() && state.getFluidState().isEmpty() && !TravelBuilder.fire(state);
		});
		if (cell == null) return false;
		here.asked = center;
		BlockPos from = center;
		cells.replaceAll(old -> new Cell(old.at().offset(cell.subtract(from)), old.face(), old.jump()));
		center = cell;
		return true;
	}

	/** The floor under a wall cell with nothing below it, laid out from the block underfoot; null when it stays as it is. */
	private ServerController floorUnder(ServerPlayer player, Cell cell, SeenTerrain.Reader<BlockState> seen, long now) {
		BlockPos at = cell.at(), below = at.below();
		if (here == null || cellTicks < ShelterHere.LAY_AFTER || cell.face() != Direction.UP || cell.jump() || at.getY() != center.getY() || !here.tried.add(at)) return null;
		BlockState under = seen.known(below.getX(), below.getY(), below.getZ());
		if (under != null && !under.canBeReplaced()) return null;
		Direction out = opening;
		for (Direction side : Direction.Plane.HORIZONTAL) if (center.relative(side).equals(at)) out = side;
		return environment.lay(below, out, Math.min(deadline, now + ShelterHere.LAY_MS), state -> input.apply(player, state), input::release);
	}

	/** Held through the approach, jump placements and the obstruction-clearing child. */
	public ServerShelterController crouched(boolean crouched) {
		this.crouched = crouched;
		return this;
	}

	@Override
	public TickResult tick(ServerPlayer player, long now) {
		// Laying a floor ends by itself at the deadline, with the body back from the edge.
		if (now >= deadline && (here == null || here.laying == null)) return finish(player, "SHELTER_TIMEOUT", "Time limit reached", true);
		if (!player.isAlive()) return finish(player, "AGENT_DEAD", "Body died while building", false);
		if (!HazardExits.fireResistant(player) && HazardExits.contact(player) == HazardExits.Contact.LAVA)
			return finish(player, "IN_LAVA", "Construction cannot continue in damaging lava", false);
		BlockPos flame = touchingFire(player);
		if (flame != null && !flame.equals(clearingAt)) {
			if (approach != null) { approach.cancel(player); approach = null; }
			if (clearing != null) clearing.cancel(player);
			clearing = null; clearingAt = flame; clearAimTicks = 0;
			if (here != null && here.laying != null) { here.laying.cancel(player); here.laying = null; }
		}
		if (here != null && here.laying != null) {
			TickResult laid = here.laying.tick(player, now);
			if (laid.state() == State.RUNNING) return TickResult.running(progress());
			here.laying.cancel(player); here.laying = null;
			if (laid.state() == State.SUCCEEDED) { supports++; cellTicks = 0; }
			else here.unlaid = "; " + laid.message();
			// It may have laid the block from another cell: back to the middle first.
			building = false;
			return TickResult.running(progress());
		}
		if (clearingAt != null) return clearTick(player, now);
		// Navigation gets to the cell; ordinary crouched input centres the body inside its narrow walls.
		BlockState floor = SeenTerrain.of(player).known(center.getX(), center.getY()-1, center.getZ());
		// The floor under a body standing in the interior is felt, not seen; navigation will not arrive on an unseen floor.
		if (floor == null && player.onGround() && feetCell(player).equals(center)) floor = player.level().getBlockState(center.below());
		if (feetCell(player).equals(center) && player.onGround() && Math.abs(player.getY()-center.getY())<0.2D
				&& floor != null && walls(floor, player, center.below())
				&& (Math.abs(player.getX()-center.getX()-0.5D)>0.12D || Math.abs(player.getZ()-center.getZ()-0.5D)>0.12D)) {
			if (approach != null) { approach.cancel(player); approach = null; }
			float[] keys = BrinkGuard.keysToward(player.getYRot(), center.getX()+0.5D-player.getX(), center.getZ()+0.5D-player.getZ());
			input.apply(player, new AgentInputState(keys[0],keys[1],false,true,false,false,false,
					player.getYRot(),player.getXRot(),player.getInventory().getSelectedSlot(),InteractionHand.MAIN_HAND));
			return TickResult.running(progress());
		}
		if (!building) {
			Vec3 target = Vec3.atBottomCenterOf(center);
			if (offCentre(player, target)) {
				// Centering outranks navigation; give up its keys while navigation owns the approach.
				input.release();
				if (approach == null) approach = new ServerNavigationController(target, 0.35D, false, now, Math.max(1, deadline - now), false).crouched(crouched);
				TickResult result = approach.tick(player, now);
				if (result.state() == State.RUNNING) return result;
				approach.cancel(player);
				approach = null;
				if (result.state() != State.SUCCEEDED && !(ShelterHere.noWay(result.reasonCode()) && moved(player))) return finish(player, result.reasonCode(), result.message(), false);
				return TickResult.running(progress());
			}
			building = true;
		}
		if (Math.abs(player.getX() - center.getX() - 0.5D) > 0.65D || Math.abs(player.getZ() - center.getZ() - 0.5D) > 0.65D
				|| player.getY() < center.getY() - 0.2D) {
			if (player.position().distanceToSqr(Vec3.atBottomCenterOf(center)) > 16.0D)
				return finish(player, "SHELTER_DISPLACED", "Body was pushed beyond the local construction site; partial walls remain", false);
			// A shove before the walls close is still a construction task: return over acquired safe terrain.
			input.release(); building = false; cellTicks = 0;
			return TickResult.running(progress());
		}
		if (index == cells.size() && sealed) {
			input.release();
			return TickResult.succeeded("SHELTER_BUILT", facts() + "; sealed: every side, the roof and the window are solid; dig out a wall to leave");
		}
		if (index == cells.size()) {
			BlockPos window = center.relative(opening).above();
			BlockState state = SeenTerrain.of(player).known(window.getX(), window.getY(), window.getZ());
			if (state == null) {
				input.release(); ServerLookController.turnToward(player, Vec3.atCenterOf(window));
				return TickResult.running(progress());
			}
			if (!state.getFluidState().isEmpty()) return finish(player, "SHELTER_BLOCKED", "Window " + describe(player, window, state) + " contains fluid", false);
			if (!state.isAir()) { clearingAt = window; clearAimTicks = 0; return clearTick(player, now); }
			input.release();
			if (!ServerLookController.turnToward(player, Vec3.atCenterOf(window))) return TickResult.running(progress());
			return TickResult.succeeded("SHELTER_BUILT", facts() + "; stay inside, fight through the " + opening.getSerializedName() + " eye-height window above the sill with pursue:false");
		}
		Cell cell = cells.get(index);
		if (cell.jump() && !checkedCeiling) {
			// The cap is scaffolding for a new ceiling; once the ceiling exists it hides the cap, so inspect the underside instead.
			BlockPos roof = center.above(2);
			input.release();
			if (!ServerLookController.turnToward(player, Vec3.atCenterOf(roof))) return TickResult.running(progress());
			BlockState ceiling = SeenTerrain.of(player).known(roof.getX(), roof.getY(), roof.getZ());
			checkedCeiling = true;
			if (ceiling != null && walls(ceiling, player, roof)) {
				index++; cellTicks = 0;
				return TickResult.running(progress());
			}
		}
		SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
		BlockPos at = cell.at();
		BlockState known = seen.known(at.getX(), at.getY(), at.getZ());
		if (known != null && walls(known, player, at)) {
			index++; cellTicks = 0;
			return TickResult.running(progress());
		}
		if (known != null && !known.canBeReplaced()) {
			clearingAt = at; clearAimTicks = 0;
			return clearTick(player, now);
		}
		// Re-checked each tick until seen support is found; each ground cell gets at most one insertion.
		if (cell.face() == Direction.UP && !cell.jump() && at.getY() == center.getY() && !supportChecked.contains(at)) {
			List<Cell> extra = support(center, at, p -> {
				BlockState state = seen.known(p.getX(), p.getY(), p.getZ());
				return state == null ? Seen.UNKNOWN : walls(state, player, p) ? Seen.SOLID
						: state.canBeReplaced() ? Seen.OPEN : Seen.OTHER;
			});
			if (!extra.isEmpty()) {
				supportChecked.add(at);
				if (extra.getLast().at().equals(at)) cells.set(index, extra.getLast());
				else { cells.addAll(index, extra); supports += extra.size(); }
				cellTicks = 0;
				return TickResult.running(progress());
			}
		}
		net.minecraft.world.phys.AABB cellBox = new net.minecraft.world.phys.AABB(at);
		if (player.getBoundingBox().intersects(cellBox)) {
			input.release(); building = false; cellTicks = 0;
			return TickResult.running(progress());
		}
		var occupant = player.level().getEntitiesOfClass(net.minecraft.world.entity.LivingEntity.class, cellBox, mob -> mob != player && mob.isAlive());
		if (!occupant.isEmpty()) return finish(player, "SHELTER_BLOCKED", net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(occupant.getFirst().getType())
				+ " stands in the wall cell " + at.toShortString(), false);
		ServerController laying = floorUnder(player, cell, seen, now);
		if (laying != null) {
			here.laying = laying;
			input.release();
			return TickResult.running(progress());
		}
		if (++cellTicks > 80) return finish(player, crouched ? "SNEAK_SHELTER_BLOCKED" : "SHELTER_BLOCKED",
				"Could not repair " + describe(player, at, known) + (crouched ? " while holding sneak:true; construction handed back crouched: " : ": ") + refusal + (here == null ? "" : here.unlaid), false);
		Vec3 aim = Vec3.atCenterOf(at.relative(cell.face().getOpposite())).add(cell.face().getStepX() * 0.499D, cell.face().getStepY() * 0.499D, cell.face().getStepZ() * 0.499D);
		try { aim = environment.aim(player, at, cell.face()); }
		catch (AgentDomainException blocked) { refusal = blocked.code() + ": " + blocked.getMessage(); }
		boolean jump = cell.jump() && cellTicks % 20 < 10;
		AgentInputState look = AgentInputStates.lookingAt(player, aim, 0, 0, jump, crouched, false, false, false, InteractionHand.MAIN_HAND);
		float yaw = AgentInputStates.turnYaw(player.getYRot(), look.yaw());
		float pitch = AgentInputStates.turnPitch(player.getXRot(), look.pitch());
		input.apply(player, new AgentInputState(0, 0, jump, crouched, false, false, false, yaw, pitch,
				player.getInventory().getSelectedSlot(), InteractionHand.MAIN_HAND));
		if (Math.abs(AgentInputStates.shortestAngleDelta(yaw, look.yaw())) > 1 || Math.abs(pitch - look.pitch()) > 1)
			return TickResult.running(progress());
		if (!cell.jump() && !player.onGround()) return TickResult.running(progress());
		try {
			String why = environment.place(player, at, cell.face());
			if (why == null) { placed++; index++; cellTicks = 0; }
			else refusal = why;
		} catch (AgentDomainException blocked) {
			refusal = blocked.code() + ": " + blocked.getMessage();
			if (List.of("ITEM_NOT_FOUND", "PROTECTION_DENIED", "TARGET_OCCUPIED").contains(blocked.code()))
				return finish(player, blocked.code(), "Could not repair " + describe(player, at, known) + ": " + refusal, false);
		}
		return TickResult.running(progress());
	}

	private BlockPos touchingFire(ServerPlayer player) {
		var box = player.getBoundingBox(); var seen = SeenTerrain.of(player);
		for (int x=(int)Math.floor(box.minX+1e-5);x<=(int)Math.floor(box.maxX-1e-5);x++)
			for (int y=(int)Math.floor(box.minY+1e-5);y<=(int)Math.floor(box.maxY-1e-5);y++)
				for (int z=(int)Math.floor(box.minZ+1e-5);z<=(int)Math.floor(box.maxZ-1e-5);z++)
					if (TravelBuilder.fire(seen.known(x,y,z))) return new BlockPos(x,y,z);
		return null;
	}

	private TickResult clearTick(ServerPlayer player, long now) {
		input.release();
		BlockState current = SeenTerrain.of(player).known(clearingAt.getX(), clearingAt.getY(), clearingAt.getZ());
		if (!TravelBuilder.fire(current) && (Math.abs(player.getX()-center.getX()-0.5D)>0.65D || Math.abs(player.getZ()-center.getZ()-0.5D)>0.65D)) {
			if (clearing != null) clearing.cancel(player);
			clearing = null; clearingAt = null; building = false;
			return TickResult.running(progress());
		}
		if (clearing == null) {
			BlockState state = SeenTerrain.of(player).known(clearingAt.getX(), clearingAt.getY(), clearingAt.getZ());
			if (state != null && state.isAir()) { clearingAt = null; return TickResult.running(progress()); }
			if (state != null && state.hasBlockEntity()) return finish(player, "SHELTER_BLOCKED", "Not clearing block entity " + describe(player, clearingAt, state), false);
			Vec3 aim = dev.agaminggod.mineagen.server.runtime.TargetSightline.block(player.level(),
					net.minecraft.world.phys.shapes.CollisionContext.of(player), player.getEyePosition(), clearingAt, player.blockInteractionRange(), null);
			if (++clearAimTicks > 80) return finish(player, crouched ? "SNEAK_SHELTER_BLOCKED" : "SHELTER_BLOCKED",
					"Cannot reach obstruction " + describe(player, clearingAt, state) + (crouched ? " while holding sneak:true; construction handed back crouched: " : ": ") + refusal, false);
			if (!ServerLookController.turnToward(player, aim == null ? Vec3.atCenterOf(clearingAt) : aim)) return TickResult.running(progress());
			if (state != null) {
				int slot = ServerDigController.toolSlot(player, state);
				if (slot == -2 || slot == -3) return finish(player, slot == -2 ? "NO_TOOL" : "TOOL_WORN", "Clearing " + clearingAt.toShortString() + " needs a usable hotbar tool", false);
				if (slot >= 0) player.getInventory().setSelectedSlot(slot);
			}
			// All lower walls stand before y+2 cap/roof cells; staying upright avoids lowering the eye behind the y+1 wall.
			boolean clearCrouch = crouched && clearingAt.getY() < center.getY() + 2;
			try { clearing = environment.clear(player, clearingAt, clearCrouch, Math.min(60_000L, Math.max(1L, deadline-now))); }
			catch (AgentDomainException blocked) {
				refusal = blocked.code() + ": " + blocked.getMessage();
				if (blocked.code().equals("TARGET_NOT_VISIBLE")) return TickResult.running(progress());
				return finish(player, blocked.code(), "Cannot clear " + describe(player, clearingAt, state) + ": " + refusal, false);
			}
		}
		TickResult step = clearing.tick(player, now);
		if (step.state() == State.RUNNING) return TickResult.running(progress());
		clearing.cancel(player); clearing = null;
		BlockState state = SeenTerrain.of(player).known(clearingAt.getX(),clearingAt.getY(),clearingAt.getZ());
		if (step.state() == State.SUCCEEDED || state != null && state.isAir()) {
			if (step.state() == State.SUCCEEDED) cleared++;
			clearingAt = null; cellTicks = 0;
			return TickResult.running(progress());
		}
		if (step.reasonCode().equals("ON_FIRE")) { clearingAt = null; return TickResult.running(progress()); }
		return finish(player, step.reasonCode(), step.message(), false);
	}

	private static String describe(ServerPlayer player, BlockPos at, BlockState state) {
		return (state == null ? "unknown cell" : net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString())
				+ " at " + at.toShortString();
	}

	private double progress() { return (double) index / cells.size(); }
	private String facts() { return "Shelter interior=" + center.toShortString() + "; opening=" + opening.getSerializedName()
			+ "; placed=" + placed + "; cleared=" + cleared + (here != null && here.asked != null ? "; no way to stand at " + here.asked.toShortString() + ", so it goes round where the body is" : "") + (supports > 0 ? "; supports=" + supports : "") + "; completed=" + index + "/" + cells.size(); }
	private TickResult finish(ServerPlayer player, String code, String message, boolean timeout) {
		cancel(player);
		return timeout ? TickResult.timedOut(code, facts() + "; " + message, progress()) : TickResult.failed(code, facts() + "; " + message, progress());
	}
	@Override
	public void resumed(ServerPlayer player) {
		if (here != null && here.laying != null) here.laying.resumed(player);
	}

	@Override
	public void cancel(ServerPlayer player) {
		if (approach != null) approach.cancel(player);
		if (clearing != null) clearing.cancel(player);
		if (here != null && here.laying != null) { here.laying.cancel(player); here.laying = null; }
		input.release();
	}
}
