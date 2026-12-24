package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import dev.agaminggod.mineagen.server.runtime.controller.ServerDigController.Pattern;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputRuntime;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Mth;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.Tool;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Whole dig orders, from the first tick to the last, by a body that walks, falls, looks and mines as its keys say. In solid
 * rock the blocks gone are exactly those of the asked shape; through caves, pools and lava the body ends the order safe.
 * On {@link EndermanHuntTickVerification}'s level and body.
 */
public final class DigOrderVerification {
	private static final java.lang.reflect.Method LAVA_BEHIND;
	private static int assertions;

	static {
		try {
			// The game's own rule for lava beside a block, as an order gets it.
			LAVA_BEHIND = dev.agaminggod.mineagen.server.runtime.ServerActionExecutor.class.getDeclaredMethod("lavaBehind", ServerPlayer.class, BlockPos.class);
			LAVA_BEHIND.setAccessible(true);
		} catch (NoSuchMethodException missing) {
			throw new ExceptionInInitializerError(missing);
		}
	}

	private DigOrderVerification() {
	}

	public static int verify() throws Exception {
		assertions = 0;
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		Map<ServerPlayer, Object> seenPlayers = EndermanHuntTickVerification.seenTerrainPlayers();
		Field sweptAt = SeenTerrain.class.getDeclaredField("sweptAt");
		sweptAt.setAccessible(true);
		Map<ServerPlayer, Object> savedPlayers = new IdentityHashMap<>(seenPlayers);
		long savedSweptAt = sweptAt.getLong(null);
		seenPlayers.clear();
		var bare = SpawnerHoldTickVerification.bindBareItems();
		Map<Holder.Reference<Fluid>, List<TagKey<Fluid>>> fluids = new HashMap<>();
		for (Fluid fluid : List.of(Fluids.WATER, Fluids.FLOWING_WATER, Fluids.LAVA, Fluids.FLOWING_LAVA)) {
			var holder = fluid.builtInRegistryHolder();
			fluids.put(holder, holder.tags().toList());
			bindTags(holder, List.of(fluid == Fluids.WATER || fluid == Fluids.FLOWING_WATER ? FluidTags.WATER : FluidTags.LAVA));
		}
		try (var fixture = EndermanHuntTickVerification.Fixture.create()) {
			fixture.player.setId(30_005);
			verifySolidRock(fixture);
			verifyCaves(fixture);
		} finally {
			for (var entry : fluids.entrySet()) bindTags(entry.getKey(), entry.getValue());
			SpawnerHoldTickVerification.unbind(bare);
			seenPlayers.clear();
			seenPlayers.putAll(savedPlayers);
			sweptAt.setLong(null, savedSweptAt);
		}
		return assertions;
	}

	private static void bindTags(Holder.Reference<Fluid> holder, List<TagKey<Fluid>> tags) throws Exception {
		var bind = Holder.Reference.class.getDeclaredMethod("bindTags", java.util.Collection.class);
		bind.setAccessible(true);
		bind.invoke(holder, tags);
	}

	/** Every shape in every direction: the body ends where the shape leads and only the shape's blocks are gone. */
	private static void verifySolidRock(EndermanHuntTickVerification.Fixture fixture) throws Exception {
		Random random = new Random(26L);
		for (int order = 0; order < 10; order++) try {
			Pattern pattern = Pattern.values()[order % Pattern.values().length];
			Direction heading = Direction.from2DDataValue(random.nextInt(4));
			int far = 3 + random.nextInt(3);
			World world = new World(fixture, random, heading);
			BlockPos start = world.start, end = start;
			Set<BlockPos> shape = new HashSet<>();
			int steps = 0;
			while (pattern == Pattern.STEEP_DOWN ? start.getY() - end.getY() < far : steps < far) {
				BlockPos ahead = pattern == Pattern.SHAFT && steps % 2 == 1 ? end.relative(heading.getOpposite()) : end.relative(heading);
				shape.add(ahead);
				shape.add(ahead.above());
				switch (pattern) {
					case STAIRS_DOWN, SHAFT -> shape.add(end = ahead.below());
					case STEEP_DOWN -> {
						shape.add(ahead.below());
						shape.add(end = ahead.below(2));
					}
					case STAIRS_UP -> {
						shape.remove(ahead);
						shape.add(ahead.above(2));
						shape.add(end.above(2));
						end = ahead.above();
					}
					case TUNNEL -> end = ahead;
				}
				steps++;
			}
			shape.removeAll(Set.of(start, start.above()));
			Integer goalY = pattern == Pattern.TUNNEL ? null : pattern.down() ? Integer.valueOf(start.getY() - far) : Integer.valueOf(start.getY() + far);
			Integer goalX = pattern == Pattern.TUNNEL && heading.getStepX() != 0 ? Integer.valueOf(end.getX()) : null;
			Integer goalZ = pattern == Pattern.TUNNEL && heading.getStepZ() != 0 ? Integer.valueOf(end.getZ()) : null;
			var dig = new ServerDigController(pattern, goalY, goalX, goalZ, pattern == Pattern.TUNNEL ? null : heading, 200, 120_000L, fixture.now, world)
					.continuationOptions("small", false, List.of());
			var result = world.run(dig, 1_500);
			String where = pattern.wireName() + " " + heading.getName() + " by " + far + " from " + start.toShortString() + ": " + result;
			check(result.state() == ServerController.State.SUCCEEDED && result.reasonCode().equals("DIG_GOAL_REACHED"), "reaches the goal, " + where + world.trail());
			check(fixture.player.blockPosition().equals(end), "stands at " + end.toShortString() + ", " + where);
			check(world.mined.equals(shape), "digs " + shape + " and not " + world.mined + ", " + where);
			check(result.message().contains(shape.size() + " blocks mined in " + steps + " steps"), "tells what it dug, " + shape.size() + " in " + steps + ", " + where);
			check(world.keysUp(), "lets go of the keys, " + where);
			check(world.hurt == 0.0F, "comes to no harm, " + where);
		} catch (AssertionError | RuntimeException failure) {
			failures.add(describe(failure));
		}
	}

	private static final List<String> failures = new ArrayList<>();

	private static String describe(Throwable failure) {
		StringBuilder text = new StringBuilder(failure.toString());
		if (!(failure instanceof AssertionError)) for (int depth = 0; depth < Math.min(9, failure.getStackTrace().length); depth++) text.append(" < ").append(failure.getStackTrace()[depth]);
		return text.toString();
	}

	/** What lies in the way of an order through caves. */
	private enum Way { DRY, NO_BLOCKS, LAVA, WATER }

	private static void verifyCaves(EndermanHuntTickVerification.Fixture fixture) throws Exception {
		Random random = new Random(27L);
		Map<String, Integer> ends = new TreeMap<>();
		List<String> stops = new ArrayList<>();
		for (int order = 0; order < 100; order++) try {
			Pattern pattern = Pattern.values()[order % Pattern.values().length];
			Way way = Way.values()[order / Pattern.values().length % Way.values().length];
			Direction heading = Direction.from2DDataValue(random.nextInt(4));
			int far = 6 + random.nextInt(8);
			World world = new World(fixture, random, heading);
			world.caves(random, pattern, heading, far, way);
			fixture.player.getInventory().setItem(3, way == Way.NO_BLOCKS ? ItemStack.EMPTY : new ItemStack(Items.COBBLESTONE, 64));
			BlockPos start = world.start, goal = start.relative(heading, far);
			var dig = new ServerDigController(pattern, pattern == Pattern.TUNNEL ? null : pattern.down() ? Integer.valueOf(start.getY() - far) : Integer.valueOf(start.getY() + far),
					pattern == Pattern.TUNNEL ? Integer.valueOf(goal.getX()) : null, pattern == Pattern.TUNNEL ? Integer.valueOf(goal.getZ()) : null,
					pattern == Pattern.TUNNEL ? null : heading, 300, 240_000L, fixture.now, world)
					.continuationOptions("small", random.nextBoolean(), List.of()).climbsInTheOpen(true);
			var result = world.run(dig, 5_000);
			String where = "order " + order + " " + way + ", " + pattern.wireName() + " " + heading.getName() + " by " + far + " from " + start.toShortString() + ", " + world.ticks + " ticks: " + result;
			String end = result.reasonCode();
			ends.merge(way + " " + pattern.wireName() + " " + end, 1, Integer::sum);
			boolean there = end.equals("DIG_GOAL_REACHED");
			if (!there) stops.add(where + world.trail());
			world.rest(20);
			check(world.faults.isEmpty(), world.faults + ", " + where + world.trail());
			check(!world.burned, "touches lava, " + where + world.trail());
			check(world.hurt <= 1.0F, "falls more than four blocks: " + world.hurt + " health, " + where + world.trail());
			check(result.state() != ServerController.State.RUNNING && world.keysUp(), "ends and lets go of the keys, " + where);
			if (there) {
				BlockPos at = fixture.player.blockPosition();
				check(pattern == Pattern.TUNNEL ? at.getX() == goal.getX() && at.getZ() == goal.getZ()
						: pattern.down() ? at.getY() <= start.getY() - far : at.getY() >= start.getY() + far, "is not where it says, " + at + ", " + where);
			}
			check(there || way != Way.DRY, "a player with 64 blocks gets through dry caves, " + where + world.trail());
		} catch (AssertionError | RuntimeException failure) {
			failures.add("order " + order + " " + describe(failure));
		}
		List<String> lines = new ArrayList<>(List.of("ends " + ends));
		for (String failure : failures) lines.add("failure " + failure);
		for (String stop : stops) lines.add("stop " + stop);
		if (java.nio.file.Files.isDirectory(java.nio.file.Path.of("break-out/java"))) java.nio.file.Files.write(java.nio.file.Path.of("break-out/java/dig-" + System.nanoTime() + ".txt"), lines);
		check(false, "TRIAL ends " + ends + " failures " + failures.size());
	}

	private static void check(boolean condition, String what) {
		assertions++;
		if (!condition) throw new AssertionError(what);
	}

	/** Rock round a two-high pocket the body stands in, and vanilla's walk, fall and mining for it. */
	private static final class World implements ServerDigController.Environment {
		private static final double WIDTH = 0.6D, HEIGHT = 1.8D;
		private final EndermanHuntTickVerification.Fixture fixture;
		private final ServerPlayer player;
		final BlockPos start;
		final Set<BlockPos> mined = new HashSet<>();
		private final List<String> trail = new ArrayList<>();
		private Vec3 at, speed = Vec3.ZERO;
		private boolean ground = true, crouched;
		private double fell;
		private BlockPos hitting;
		private int hits;
		/** What no player would do. */
		final List<String> faults = new ArrayList<>();
		int ticks;
		boolean burned;
		float hurt;

		World(EndermanHuntTickVerification.Fixture fixture, Random random, Direction facing) throws Exception {
			this.fixture = fixture;
			this.player = fixture.player;
			start = new BlockPos(random.nextInt(60) - 30, 30 + random.nextInt(10), random.nextInt(60) - 30);
			fixture.level.blocks.clear();
			set(start, Blocks.AIR);
			set(start.above(), Blocks.AIR);
			at = Vec3.atBottomCenterOf(start);
			fixture.body.health(20.0F);
			fixture.body.lava(false);
			look(facing.toYRot() + random.nextFloat() * 90.0F - 45.0F);
			player.setXRot(0.0F);
			player.getInventory().setItem(3, ItemStack.EMPTY);
			ItemStack pickaxe = new ItemStack(Items.IRON_PICKAXE);
			pickaxe.set(DataComponents.TOOL, new Tool(List.of(Tool.Rule.minesAndDrops(HolderSet.direct(Blocks.WARPED_NYLIUM.builtInRegistryHolder(),
					Blocks.COBBLESTONE.builtInRegistryHolder()), 6.0F)), 1.0F, 1, true));
			player.getInventory().setItem(1, pickaxe);
			put();
			fixture.level.time += 5L;
			SeenTerrain.forget(player);
			SeenTerrain.of(player);
		}

		/** Rooms of air on and beside the way, some with a pool of lava or water on the floor. */
		void caves(Random random, Pattern pattern, Direction heading, int far, Way way) {
			int slope = pattern == Pattern.TUNNEL ? 0 : pattern.down() ? -1 : 1;
			for (int room = 2 + random.nextInt(4); room > 0; room--) {
				int along = 2 + random.nextInt(far);
				BlockPos middle = (pattern == Pattern.SHAFT ? start : start.relative(heading, pattern == Pattern.STEEP_DOWN ? along / 2 : along)).above(along * slope);
				BlockPos low = middle.offset(-random.nextInt(5), -random.nextInt(5), -random.nextInt(5));
				BlockPos high = low.offset(1 + random.nextInt(6), 1 + random.nextInt(5), 1 + random.nextInt(6));
				boolean pool = (way == Way.LAVA || way == Way.WATER) && random.nextInt(2) == 0;
				for (BlockPos cell : BlockPos.betweenClosed(low, high)) {
					// The pocket keeps its walls and floor.
					if (Math.abs(cell.getX() - start.getX()) + Math.abs(cell.getZ() - start.getZ()) <= 1 && Math.abs(cell.getY() - start.getY()) <= 2) continue;
					set(cell.immutable(), pool && cell.getY() == low.getY() ? way == Way.LAVA ? Blocks.LAVA : Blocks.WATER : Blocks.AIR);
				}
			}
			SeenTerrain.forget(player);
		}

		private void set(BlockPos cell, net.minecraft.world.level.block.Block block) {
			fixture.level.blocks.put(cell, block.defaultBlockState());
		}

		private boolean solid(BlockPos cell) {
			BlockState state = fixture.level.getBlockState(cell);
			return !state.isAir() && state.getFluidState().isEmpty();
		}

		ServerController.TickResult run(ServerDigController dig, int ticks) throws Exception {
			ServerController.TickResult result = null;
			for (int tick = 0; tick < ticks; tick++) {
				fixture.level.time++;
				fixture.now += 50L;
				player.tickCount++;
				ticks++;
				result = dig.tick(player, fixture.now);
				if (result.state() != ServerController.State.RUNNING) return result;
				AgentInputState keys = AgentInputRuntime.controller(player).currentState(AgentInputRuntime.requireAgentId(player)).orElse(null);
				if (trail.size() > 12) trail.removeFirst();
				trail.add(String.format(java.util.Locale.ROOT, " | %d: %.2f %.2f %.2f %s", tick, at.x, at.y, at.z, keys == null ? "-" : "f" + keys.forward()
						+ (keys.jump() ? " jump" : "") + (keys.sneak() ? " sneak" : "") + (keys.attack() ? " attack" : "") + " yaw " + Math.round(keys.yaw()) + " pitch " + Math.round(keys.pitch())));
				live(keys);
			}
			return result;
		}

		/** Stands with no key held: an order that ended on an edge or in the air shows here. */
		void rest(int ticks) throws Exception {
			for (int tick = 0; tick < ticks; tick++) live(null);
		}

		boolean keysUp() {
			return AgentInputRuntime.controller(player).currentState(AgentInputRuntime.requireAgentId(player)).isEmpty();
		}

		String trail() {
			return String.join("", trail);
		}

		/** One game tick of a body holding these keys. */
		private void live(AgentInputState keys) throws Exception {
			boolean sneak = crouched = keys != null && keys.sneak();
			double forward = keys == null ? 0.0D : keys.forward() * 0.98D * (sneak ? 0.3D : 1.0D), strafe = keys == null ? 0.0D : keys.strafe() * 0.98D * (sneak ? 0.3D : 1.0D);
			if (keys != null) {
				look(keys.yaw());
				player.setXRot(keys.pitch());
			}
			mine(keys != null && keys.attack());
			if (keys != null && keys.jump() && ground) speed = new Vec3(speed.x, 0.42D, speed.z);
			double push = ground ? 0.1D : 0.02D, sin = Math.sin(Math.toRadians(player.getYRot())), cos = Math.cos(Math.toRadians(player.getYRot()));
			double vx = speed.x + (strafe * cos - forward * sin) * push, vy = speed.y, vz = speed.z + (forward * cos + strafe * sin) * push;
			// A crouched body stops at an edge.
			if (sneak && ground && vy <= 0.0D) {
				while (vx != 0.0D && free(at.add(vx, -0.6D, 0.0D))) vx = Math.abs(vx) < 0.05D ? 0.0D : vx - Math.signum(vx) * 0.05D;
				while (vz != 0.0D && free(at.add(0.0D, -0.6D, vz))) vz = Math.abs(vz) < 0.05D ? 0.0D : vz - Math.signum(vz) * 0.05D;
				while (vx != 0.0D && vz != 0.0D && free(at.add(vx, -0.6D, vz))) {
					vx = Math.abs(vx) < 0.05D ? 0.0D : vx - Math.signum(vx) * 0.05D;
					vz = Math.abs(vz) < 0.05D ? 0.0D : vz - Math.signum(vz) * 0.05D;
				}
			}
			double movedY = slide(1, vy);
			boolean landed = vy < 0.0D && movedY != vy;
			if (movedY < 0.0D) fell -= movedY;
			double movedX, movedZ;
			if (Math.abs(vx) < Math.abs(vz)) {
				movedZ = slide(2, vz);
				movedX = slide(0, vx);
			} else {
				movedX = slide(0, vx);
				movedZ = slide(2, vz);
			}
			double drag = ground ? 0.546D : 0.91D;
			speed = new Vec3(movedX == vx ? vx * drag : 0.0D, ((movedY == vy ? vy : 0.0D) - 0.08D) * 0.98D, movedZ == vz ? vz * drag : 0.0D);
			ground = landed;
			if (landed) {
				float damage = Mth.ceil(fell - 3.0D - 1.0E-6D);
				if (damage > 0.0F) {
					hurt += damage;
					fixture.body.health(player.getHealth() - damage);
				}
				fell = 0.0D;
			}
			put();
			AABB box = player.getBoundingBox();
			for (BlockPos cell : BlockPos.betweenClosed(BlockPos.containing(box.minX, box.minY, box.minZ), BlockPos.containing(box.maxX, box.maxY, box.maxZ)))
				if (fixture.level.getBlockState(cell).is(Blocks.LAVA)) burned = true;
		}

		private void look(float yaw) {
			player.setYRot(yaw);
			player.setYHeadRot(yaw);
		}

		private void put() throws Exception {
			fixture.move(at);
			player.setDeltaMovement(speed);
			player.fallDistance = 0;
			fixture.body.airborne(!ground);
			fixture.body.crouched(crouched);
		}

		private boolean free(Vec3 feet) {
			for (BlockPos cell : BlockPos.betweenClosed(Mth.floor(feet.x - WIDTH / 2.0D + 1.0E-7D), Mth.floor(feet.y + 1.0E-7D), Mth.floor(feet.z - WIDTH / 2.0D + 1.0E-7D),
					Mth.floor(feet.x + WIDTH / 2.0D - 1.0E-7D), Mth.floor(feet.y + HEIGHT - 1.0E-7D), Mth.floor(feet.z + WIDTH / 2.0D - 1.0E-7D)))
				if (solid(cell)) return false;
			return true;
		}

		/** Moves along one axis up to the first wall, and says how far. */
		private double slide(int axis, double distance) {
			if (distance == 0.0D) return 0.0D;
			Vec3 to = moved(axis, distance);
			if (free(to)) {
				at = to;
				return distance;
			}
			// Against the face: the body's leading side stops at a whole block.
			double side = axis == 1 ? distance > 0.0D ? HEIGHT : 0.0D : Math.signum(distance) * WIDTH / 2.0D;
			double now = (axis == 0 ? at.x : axis == 1 ? at.y : at.z) + side;
			double face = distance > 0.0D ? Math.ceil(now - 1.0E-7D) : Math.floor(now + 1.0E-7D);
			double left = face - now;
			at = moved(axis, left);
			return Math.abs(left) < 1.0E-7D ? 0.0D : left;
		}

		private Vec3 moved(int axis, double distance) {
			return at.add(axis == 0 ? distance : 0.0D, axis == 1 ? distance : 0.0D, axis == 2 ? distance : 0.0D);
		}

		/** The held attack key breaks the block in the crosshair after four ticks on it. */
		private void mine(boolean attack) {
			BlockPos aimed = attack && carpet.script.utils.Tracer.rayTrace(player, 1.0F, player.blockInteractionRange(), false) instanceof BlockHitResult hit
					&& hit.getType() == HitResult.Type.BLOCK ? hit.getBlockPos().immutable() : null;
			hits = aimed != null && aimed.equals(hitting) ? hits + 1 : 0;
			hitting = aimed;
			if (aimed == null || hits < 4) return;
			var seen = SeenTerrain.of(player);
			for (Direction side : Direction.values()) {
				BlockPos beside = aimed.relative(side);
				BlockState known = seen.known(beside.getX(), beside.getY(), beside.getZ()), there = fixture.level.getBlockState(beside);
				if (known != null && known.equals(there) && !there.getFluidState().isEmpty()) faults.add("opens " + aimed.toShortString() + " beside the " + there.getBlock() + " it saw at " + beside.toShortString());
			}
			boolean stood = !free(at.add(0.0D, -0.01D, 0.0D));
			set(aimed, Blocks.AIR);
			if (stood && free(at.add(0.0D, -0.01D, 0.0D))) faults.add("digs out the block it stands on at " + aimed.toShortString());
			mined.add(aimed);
			hitting = null;
		}

		@Override
		public String lavaBehind(ServerPlayer body, BlockPos cell) {
			try {
				return (String) LAVA_BEHIND.invoke(null, body, cell);
			} catch (ReflectiveOperationException failure) {
				throw new AssertionError(failure);
			}
		}

		@Override
		public String place(ServerPlayer body, BlockPos cell, Direction face, String itemId) {
			ItemStack held = body.getInventory().getItem(3);
			if (held.isEmpty()) return "no " + itemId;
			if (!fixture.level.getBlockState(cell).canBeReplaced()) return "something is there";
			if (!solid(cell.relative(face.getOpposite()))) return "nothing to place against";
			if (body.getBoundingBox().deflate(1.0E-7D).intersects(new AABB(cell))) return "the body is in the way";
			set(cell, Blocks.COBBLESTONE);
			held.shrink(1);
			return null;
		}
	}
}
