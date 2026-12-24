package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.agent.AgentDomainException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * Makes a pickaxe for one block from what the bag holds, where the body stands: planks, sticks, a table put down (or one in
 * reach), the pickaxe, and the table taken back. The cheapest one that mines the block: stone, then wood, then iron.
 */
final class PickaxeKit implements ServerController {
	private static final long STEP_MS = 15_000L;
	private static final int MAX_STEPS = 12;
	private static final int PLACE_TICKS = 80;
	/** A broken table can be picked up after half a second; it lies beside the body. */
	private static final int PICKUP_TICKS = 25;

	private enum Phase { NEXT, LOOK, CHILD, PLACE, PICKUP }

	private final BlockState block;
	private final ServerRestController.Environment environment;
	private final String recipe;
	private final Set<BlockPos> refused = new HashSet<>();
	private Phase phase = Phase.NEXT;
	private ServerController child;
	private String childStep;
	private BlockPos spot;
	private BlockPos ownTable;
	private String refusal = "";
	private int steps;
	private int ticks;
	private int looked;
	private boolean made;
	private float health;

	/** Null when the bag cannot make a pickaxe that mines {@code block}, or already holds a sound one. */
	static PickaxeKit forBlock(ServerPlayer player, BlockState block, ServerRestController.Environment environment) {
		if (!block.requiresCorrectToolForDrops() || carries(player, block)) return null;
		boolean table = ServerRestController.tableInReach(player) != null;
		for (Item item : List.of(Items.STONE_PICKAXE, Items.WOODEN_PICKAXE, Items.IRON_PICKAXE)) {
			if (!new ItemStack(item).isCorrectToolForDrops(block)) continue;
			String recipe = BuiltInRegistries.ITEM.getKey(item).toString();
			if (CarryOnRules.next(bag(player), recipe, table) != null) return new PickaxeKit(player, block, environment, recipe);
		}
		return null;
	}

	private PickaxeKit(ServerPlayer player, BlockState block, ServerRestController.Environment environment, String recipe) {
		this.block = block;
		this.environment = environment;
		this.recipe = recipe;
		this.health = player.getHealth();
	}

	String recipe() {
		return recipe;
	}

	@Override
	public TickResult tick(ServerPlayer player, long now) {
		if (player.getHealth() < health - 0.01F) return fail(player, "DAMAGE_TAKEN", "hurt while making it");
		health = player.getHealth();
		return switch (phase) {
			case NEXT -> next(player);
			case LOOK -> look(player);
			case CHILD -> childTick(player, now);
			case PLACE -> place(player);
			case PICKUP -> {
				if (++ticks < PICKUP_TICKS && ServerRestController.count(player, stack -> stack.is(Items.CRAFTING_TABLE)) == 0) yield TickResult.running(0.9D);
				yield TickResult.succeeded("PICKAXE_MADE", "made " + recipe);
			}
		};
	}

	private TickResult next(ServerPlayer player) {
		if (made) {
			if (ownTable == null || !player.level().getBlockState(ownTable).is(Blocks.CRAFTING_TABLE)) return TickResult.succeeded("PICKAXE_MADE", "made " + recipe);
			BlockPos table = ownTable;
			return start("take the table back", () -> environment.clear(player, table, STEP_MS));
		}
		if (++steps > MAX_STEPS) return fail(player, "PICKAXE_NOT_MADE", "too many steps");
		BlockPos table = ServerRestController.tableInReach(player);
		CarryOnRules.Step step = CarryOnRules.next(bag(player), recipe, table != null);
		if (step == null) return fail(player, "PICKAXE_NOT_MADE", "the bag no longer has the materials");
		return switch (step) {
			case PLANKS -> start("planks", () -> environment.craft(player, "minecraft:planks", null, STEP_MS));
			case STICKS -> start("sticks", () -> environment.craft(player, "minecraft:stick", null, STEP_MS));
			case TABLE -> start("table", () -> environment.craft(player, "minecraft:crafting_table", null, STEP_MS));
			case PICKAXE -> table != null ? start("pickaxe", () -> environment.craft(player, recipe, table, STEP_MS)) : putDown(player);
		};
	}

	private TickResult putDown(ServerPlayer player) {
		spot = spot(player);
		if (spot == null) {
			if (looked >= 4) return fail(player, "PICKAXE_NOT_MADE", "no free cell in reach for the crafting table" + refusal);
			phase = Phase.LOOK;
			return TickResult.running(0.3D);
		}
		ticks = 0;
		phase = Phase.PLACE;
		return TickResult.running(0.4D);
	}

	/** A glance down to each side: only seen cells take the table. */
	private TickResult look(ServerPlayer player) {
		Direction side = Direction.from2DDataValue(looked);
		if (ServerLookController.turnToward(player, Vec3.atCenterOf(player.blockPosition().relative(side)).add(0.0D, -0.5D, 0.0D)) && ++looked >= 4 || looked > 0 && spot(player) != null)
			phase = Phase.NEXT;
		return TickResult.running(0.3D);
	}

	private TickResult place(ServerPlayer player) {
		if (++ticks > PLACE_TICKS) {
			refused.add(spot);
			if (refused.size() >= 3) return fail(player, "PICKAXE_NOT_MADE", "the crafting table could not be placed" + refusal);
			phase = Phase.NEXT;
			return TickResult.running(0.4D);
		}
		try {
			Vec3 aim = environment.aim(player, spot, Direction.UP, "minecraft:crafting_table");
			if (!ServerLookController.turnToward(player, aim)) return TickResult.running(0.4D);
			String why = environment.place(player, spot, Direction.UP, "minecraft:crafting_table");
			if (why != null) { refusal = ": " + why; return TickResult.running(0.4D); }
		} catch (AgentDomainException refusedNow) {
			refusal = ": " + refusedNow.code();
			return TickResult.running(0.4D);
		}
		ownTable = spot;
		phase = Phase.NEXT;
		return TickResult.running(0.5D);
	}

	private TickResult start(String step, java.util.function.Supplier<ServerController> make) {
		try {
			child = make.get();
		} catch (AgentDomainException refusedNow) {
			return childDone(null, step, refusedNow.code());
		}
		childStep = step;
		phase = Phase.CHILD;
		return TickResult.running(0.5D);
	}

	private TickResult childTick(ServerPlayer player, long now) {
		TickResult result;
		try {
			result = child.tick(player, now);
		} catch (AgentDomainException refusedNow) {
			result = TickResult.failed(refusedNow.code(), String.valueOf(refusedNow.getMessage()), 0.0D);
		}
		if (result.state() == State.RUNNING) return TickResult.running(0.5D);
		child.cancel(player);
		child = null;
		return childDone(player, childStep, result.state() == State.SUCCEEDED ? null : result.reasonCode());
	}

	private TickResult childDone(ServerPlayer player, String step, String failure) {
		// The table left standing costs four planks, never the pickaxe.
		if (made) {
			if (failure != null) return TickResult.succeeded("PICKAXE_MADE", "made " + recipe + ", left the table (" + failure + ")");
			ticks = 0;
			phase = Phase.PICKUP;
			return TickResult.running(0.9D);
		}
		if (failure != null) return TickResult.failed("PICKAXE_NOT_MADE", step + ": " + failure, 0.0D);
		if (step.equals("pickaxe")) made = true;
		phase = Phase.NEXT;
		return TickResult.running(0.6D);
	}

	private TickResult fail(ServerPlayer player, String code, String why) {
		cancel(player);
		return TickResult.failed(code, why, 0.0D);
	}

	@Override
	public void cancel(ServerPlayer player) {
		if (child != null) child.cancel(player);
		child = null;
	}

	@Override
	public void resumed(ServerPlayer player) {
		health = player.getHealth();
		if (child != null) child.resumed(player);
	}

	/** The nearest seen free cell with a seen floor, clear of the body, a step up or down at most. */
	private BlockPos spot(ServerPlayer player) {
		BlockPos feet = player.blockPosition();
		BlockPos best = null;
		int bestScore = Integer.MAX_VALUE;
		for (int dx = -2; dx <= 2; dx++) for (int dz = -2; dz <= 2; dz++) for (int dy = -1; dy <= 1; dy++) {
			BlockPos at = feet.offset(dx, dy, dz);
			int score = (dx * dx + dz * dz) * 4 + Math.abs(dy);
			if (dx == 0 && dz == 0 || score >= bestScore || refused.contains(at)) continue;
			if (!ServerRestController.open(player, at) || !ServerRestController.solid(player, at.below())) continue;
			if (player.getBoundingBox().inflate(0.1D).intersects(new net.minecraft.world.phys.AABB(at))) continue;
			bestScore = score;
			best = at;
		}
		return best;
	}

	static boolean carries(ServerPlayer player, BlockState block) {
		return ServerRestController.count(player, stack -> stack.isCorrectToolForDrops(block) && !MiningTools.worn(stack)) > 0;
	}

	private static CarryOnRules.Bag bag(ServerPlayer player) {
		return new CarryOnRules.Bag(ServerRestController.count(player, stack -> stack.is(ItemTags.LOGS)),
				ServerRestController.count(player, stack -> stack.is(ItemTags.PLANKS)), ServerRestController.count(player, stack -> stack.is(Items.STICK)),
				ServerRestController.count(player, stack -> stack.is(ItemTags.STONE_TOOL_MATERIALS)), ServerRestController.count(player, stack -> stack.is(Items.IRON_INGOT)),
				ServerRestController.count(player, stack -> stack.is(Items.CRAFTING_TABLE)) > 0);
	}
}
