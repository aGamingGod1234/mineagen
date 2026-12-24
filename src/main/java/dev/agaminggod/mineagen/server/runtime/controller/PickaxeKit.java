package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import dev.agaminggod.mineagen.server.runtime.ItemDropLedger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * Makes a pickaxe for one block from what the bag holds, where the body stands: planks, sticks, a table put down (or one in
 * reach), the pickaxe, and the table taken back. Stone, else wood; iron is never spent without the model.
 */
final class PickaxeKit implements ServerController {
	private static final long STEP_MS = 15_000L;
	private static final int MAX_STEPS = 12;
	/** Deepslate takes 15 seconds by hand. */
	private static final long NOOK_MS = 20_000L;
	private static final int MAX_NOOKS = 2;
	private static final int MAX_THROWN = 3;
	private static final int PLACE_TICKS = 80;
	/** A broken table can be picked up after half a second; it lies beside the body. */
	private static final int PICKUP_TICKS = 25;

	private enum Phase { NEXT, LOOK, CHILD, PLACE, PICKUP }

	private final BlockState block;
	private final ServerRestController.Environment environment;
	private final String recipe;
	private final Predicate<ServerPlayer> mayDrop;
	private final Set<String> keep;
	private final List<String> thrown = new ArrayList<>();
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
	private int nooks;
	private boolean made;
	private float health;

	/** Null when the bag cannot make a pickaxe that mines {@code block}, or already holds a sound one that is not kept for the ore {@code wanted}. */
	static PickaxeKit forBlock(ServerPlayer player, BlockState block, ServerRestController.Environment environment, Predicate<ServerPlayer> mayDrop, Set<String> keep, BlockPos leftTable, String wanted) {
		if (!block.requiresCorrectToolForDrops()) return null;
		if (carries(player, block) && !KeepOrePick.keeps(player.getInventory(), block, KeepOrePick.ore(wanted))) return null;
		boolean table = ServerRestController.tableInReach(player) != null;
		for (Item item : List.of(Items.STONE_PICKAXE, Items.WOODEN_PICKAXE)) {
			if (!new ItemStack(item).isCorrectToolForDrops(block)) continue;
			String recipe = BuiltInRegistries.ITEM.getKey(item).toString();
			if (CarryOnRules.next(bag(player), recipe, table) != null) {
				PickaxeKit kit = new PickaxeKit(player, block, environment, recipe, mayDrop, keep);
				// Its own table from a kit that was broken off is taken along this time.
				if (leftTable != null && leftTable.equals(ServerRestController.tableInReach(player))) kit.ownTable = leftTable;
				return kit;
			}
		}
		return null;
	}

	private PickaxeKit(ServerPlayer player, BlockState block, ServerRestController.Environment environment, String recipe, Predicate<ServerPlayer> mayDrop, Set<String> keep) {
		this.keep = keep;
		this.mayDrop = mayDrop;
		this.block = block;
		this.environment = environment;
		this.recipe = recipe;
		this.health = player.getHealth();
	}

	/** The table this kit put down, or null. */
	BlockPos table() {
		return ownTable;
	}

	boolean made() {
		return made;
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
				yield finish(player, ServerRestController.count(player, stack -> stack.is(Items.CRAFTING_TABLE)) == 0 ? ", lost the table" : "");
			}
		};
	}

	private TickResult next(ServerPlayer player) {
		if (made) {
			if (ownTable == null || !player.level().getBlockState(ownTable).is(Blocks.CRAFTING_TABLE)) return TickResult.succeeded("PICKAXE_MADE", done(""));
			BlockPos table = ownTable;
			return start(player, "take the table back", () -> environment.clear(player, table, STEP_MS));
		}
		if (++steps > MAX_STEPS) return fail(player, "PICKAXE_NOT_MADE", "too many steps");
		BlockPos table = ServerRestController.tableInReach(player);
		CarryOnRules.Step step = CarryOnRules.next(bag(player), recipe, table != null);
		if (step == null) return fail(player, "PICKAXE_NOT_MADE", "the bag no longer has the materials");
		roomFor(player, switch (step) {
			case PLANKS -> Items.OAK_PLANKS;
			case STICKS -> Items.STICK;
			case TABLE -> Items.CRAFTING_TABLE;
			case PICKAXE -> Items.WOODEN_PICKAXE;
		});
		return switch (step) {
			case PLANKS -> start(player, "planks", () -> environment.craft(player, planks(player), null, STEP_MS));
			case STICKS -> start(player, "sticks", () -> environment.craft(player, "minecraft:stick", null, STEP_MS));
			case TABLE -> start(player, "table", () -> environment.craft(player, "minecraft:crafting_table", null, STEP_MS));
			case PICKAXE -> table != null ? start(player, "pickaxe", () -> environment.craft(player, recipe, table, STEP_MS)) : putDown(player);
		};
	}

	/** A full bag throws a junk stack first (body.junkRoom's rule), so what is made has a slot. */
	private void roomFor(ServerPlayer player, Item made) {
		if (thrown.size() < MAX_THROWN && player.getInventory().getFreeSlot() < 0 && KillDropCollector.junkRoom() && mayDrop.test(player))
			thrown.addAll(KillDropCollector.throwJunk(player, new ItemStack(made), 1, KillDropCollector.junkBut(BuiltInRegistries.ITEM.getKey(made).toString(), keep), true, ItemDropLedger.Cause.DIG));
	}

	private String thrownAway() {
		return thrown.isEmpty() ? "" : ", threw away " + String.join(" and ", thrown);
	}

	/** What was made, and what it cost the bag. */
	private String done(String more) {
		return "made " + recipe + more + thrownAway();
	}

	private TickResult finish(ServerPlayer player, String table) {
		cancel(player);
		return TickResult.succeeded("PICKAXE_MADE", done(table));
	}

	/** For an order that breaks off here. */
	String soFar(ServerPlayer player) {
		return made ? done(tableLeft(player)) : "making a pickaxe was broken off" + thrownAway() + tableLeft(player);
	}

	private String tableLeft(ServerPlayer player) {
		return ownTable != null && player.level().getBlockState(ownTable).is(Blocks.CRAFTING_TABLE) ? ", left the table at " + ownTable.toShortString().replace(" ", "") : "";
	}

	private TickResult putDown(ServerPlayer player) {
		spot = spot(player);
		if (spot == null) {
			if (looked >= 4) {
				BlockPos nook = nooks++ < MAX_NOOKS ? nook(player) : null;
				if (nook == null) return fail(player, "PICKAXE_NOT_MADE", "no free cell in reach for the crafting table" + refusal);
				return start(player, "room for the table", () -> environment.clear(player, nook, NOOK_MS));
			}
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

	private TickResult start(ServerPlayer player, String step, java.util.function.Supplier<ServerController> make) {
		try {
			child = make.get();
		} catch (AgentDomainException refusedNow) {
			return childDone(player, step, refusedNow.code());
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
			if (failure != null) return finish(player, tableLeft(player) + " (" + failure + ")");
			ticks = 0;
			phase = Phase.PICKUP;
			return TickResult.running(0.9D);
		}
		if (failure != null) return fail(player, "PICKAXE_NOT_MADE", step + ": " + failure);
		if (step.equals("pickaxe")) made = true;
		phase = Phase.NEXT;
		return TickResult.running(0.6D);
	}

	private TickResult fail(ServerPlayer player, String code, String why) {
		cancel(player);
		return TickResult.failed(code, why + thrownAway() + tableLeft(player), 0.0D);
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
			int score = (dx * dx + dz * dz) * 4 + (dy < 0 ? 40 : dy);
			if (dx == 0 && dz == 0 || score >= bestScore || refused.contains(at)) continue;
			if (!ServerRestController.open(player, at) || !ServerRestController.solid(player, at.below())) continue;
			if (player.getBoundingBox().inflate(0.1D).intersects(new net.minecraft.world.phys.AABB(at))) continue;
			bestScore = score;
			best = at;
		}
		return best;
	}

	/** In a tight tunnel: the softest seen wall block beside the feet or the head, on a seen floor, with nothing wet or loose around it. */
	private BlockPos nook(ServerPlayer player) {
		BlockPos best = null;
		float softest = Float.MAX_VALUE;
		for (int dy = 1; dy >= 0; dy--) for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockPos at = player.blockPosition().above(dy).relative(side);
			if (!ServerRestController.diggable(player, at) || !ServerRestController.solid(player, at.below())) continue;
			boolean safe = true;
			for (Direction next : Direction.values()) {
				BlockState beside = SeenTerrain.of(player).known(at.getX() + next.getStepX(), at.getY() + next.getStepY(), at.getZ() + next.getStepZ());
				if (beside != null && (!beside.getFluidState().isEmpty() || next == Direction.UP && beside.getBlock() instanceof FallingBlock)) safe = false;
			}
			float hardness = player.level().getBlockState(at).getDestroySpeed(player.level(), at);
			if (!safe || hardness >= softest) continue;
			softest = hardness;
			best = at;
		}
		return best;
	}

	/** Planks of the wood the bag holds most of: "any planks" is refused when it holds two kinds. */
	private static String planks(ServerPlayer player) {
		java.util.Map<String, Integer> kinds = new java.util.TreeMap<>();
		for (int slot = 0; slot < player.getInventory().getContainerSize(); slot++) {
			ItemStack stack = player.getInventory().getItem(slot);
			if (stack.is(ItemTags.LOGS)) kinds.merge(CarryOnRules.planks(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString()), stack.getCount(), Integer::sum);
		}
		return kinds.entrySet().stream().max(java.util.Map.Entry.comparingByValue()).map(java.util.Map.Entry::getKey).orElse("minecraft:planks");
	}

	static boolean carries(ServerPlayer player, BlockState block) {
		return ServerRestController.count(player, stack -> stack.isCorrectToolForDrops(block) && !MiningTools.worn(stack)) > 0;
	}

	private static CarryOnRules.Bag bag(ServerPlayer player) {
		return new CarryOnRules.Bag(ServerRestController.count(player, stack -> stack.is(ItemTags.LOGS)),
				ServerRestController.count(player, stack -> stack.is(ItemTags.PLANKS)), ServerRestController.count(player, stack -> stack.is(Items.STICK)),
				ServerRestController.count(player, stack -> stack.is(ItemTags.STONE_TOOL_MATERIALS)), ServerRestController.count(player, stack -> stack.is(Items.CRAFTING_TABLE)) > 0);
	}
}
