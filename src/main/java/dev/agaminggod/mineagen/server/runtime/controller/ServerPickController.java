package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.runtime.InventoryRoom;
import dev.agaminggod.mineagen.server.runtime.controller.PickPlan.Plant;
import dev.agaminggod.mineagen.server.runtime.controller.PickPlan.Way;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.Vec3;

/**
 * farm job pick (switch work.farmPick): gathers a number of sugar cane, bamboo, melons, pumpkins or sweet berries as a
 * player does, leaving what grows again. As a patch (job crops, sugar cane) it cuts what is tall and plants along water.
 */
public final class ServerPickController extends ServerChoreController {
	private static final int UP = 6, DOWN = 5;
	/** A patch begun from nothing with no number asked for. */
	private static final int STARTER_PLANTS = 8;
	private static final int BUSH_RIPE_AGE = 2;
	/** What stood on a cut stalk breaks one block a tick later and falls from there. */
	private static final int FALL_TICKS = 4, FALL_TICKS_PER_BLOCK = 2;
	/** Picked with no number asked for: a stack, or less where less is grown. */
	private static final int SOME = 64;
	/** This near farmland the body goes crouched, on walks this short. */
	private static final int FIELD_EDGE = 2, CROUCHED_WALK = 8;
	private static final String OUT_OF_SIGHT = "not in reach and sight from beside it";

	private final Plant plant;
	private final boolean patch;
	private final int asked;
	/** As last seen: cells to pick now, plants that stand (a stalk by its lowest cell), soil beside water free to plant, farmland. */
	private final Set<BlockPos> ready = new HashSet<>(), standing = new HashSet<>(), banks = new HashSet<>(), farmland = new HashSet<>();
	private int before = -1, wanted = -1, picked, planted;
	private BlockPos cut;
	private int cutAt, tall;
	private boolean full;
	private Set<UUID> lay = Set.of();
	private String shortCode, shortWhy;

	ServerPickController(Plant plant, boolean patch, Integer count, BlockPos at, int radius, long timeoutMs, long now, FarmJobs.Hands hands) {
		super(at, radius, timeoutMs, now, hands);
		this.plant = plant;
		this.patch = patch;
		this.asked = count == null ? 0 : count;
	}

	@Override
	void scan(ServerPlayer player) {
		if (before < 0) before = bag(player);
		var level = player.level();
		BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
		for (int x = center.getX() - radius; x <= center.getX() + radius; x++) for (int z = center.getZ() - radius; z <= center.getZ() + radius; z++) {
			if (!level.hasChunk(x >> 4, z >> 4)) continue;
			for (int y = center.getY() - DOWN; y <= center.getY() + UP; y++) {
				cursor.set(x, y, z);
				// The live block only saves sight checks on cells this job does not care about; what counts is what was seen.
				if (!matters(level, cursor) && !remembered(cursor)) continue;
				BlockPos at = cursor.immutable();
				BlockState seen = known(player, at);
				if (seen != null) take(player, at, seen);
			}
		}
	}

	private boolean remembered(BlockPos at) {
		return ready.contains(at) || standing.contains(at) || banks.contains(at) || farmland.contains(at);
	}

	private boolean matters(Level level, BlockPos at) {
		BlockState live = level.getBlockState(at);
		if (live.isAir()) return false;
		String id = blockId(live);
		if (id.equals(plant.block) || live.is(Blocks.FARMLAND)) return true;
		return patch && PickPlan.CANE_SOIL.contains(id) && clearable(level.getBlockState(at.above()))
				&& Direction.Plane.HORIZONTAL.stream().anyMatch(side -> level.getFluidState(at.relative(side)).is(FluidTags.WATER));
	}

	private void take(ServerPlayer player, BlockPos at, BlockState seen) {
		ready.remove(at);
		standing.remove(at);
		farmland.remove(at);
		if (seen.is(Blocks.FARMLAND)) farmland.add(at);
		if (blockId(seen).equals(plant.block)) {
			switch (plant.way) {
				// Only the second cell of a stalk: the root grows on, and all above it falls.
				case STALK -> {
					standing.remove(at.above());
					// Lower cells come first in a scan; a root out of sight now is where it was seen.
					BlockPos foot = at.below();
					BlockState below = known(player, foot);
					boolean onPlant = below == null ? standing.contains(foot) || ready.contains(foot) : blockId(below).equals(plant.block);
					if (!onPlant) standing.add(at);
					else if (standing.contains(foot) || !ready.contains(foot) && seenOther(player, foot.below())) ready.add(at);
				}
				case FRUIT -> {
					standing.add(at);
					if (onEarth(player, at)) ready.add(at);
				}
				case BUSH -> {
					standing.add(at);
					if (age(seen) >= BUSH_RIPE_AGE) ready.add(at);
				}
			}
		}
		if (!patch || !PickPlan.CANE_SOIL.contains(blockId(seen))) {
			banks.remove(at);
			return;
		}
		// Soil whose top is out of sight stays as it was last seen.
		BlockState above = known(player, at.above()), over = known(player, at.above(2));
		if (above == null) return;
		if (clearable(above) && (over == null || clearable(over)) && watered(player, at)) banks.add(at);
		else banks.remove(at);
	}

	private static boolean watered(ServerPlayer player, BlockPos soil) {
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockState beside = known(player, soil.relative(side));
			if (beside != null && beside.getFluidState().is(FluidTags.WATER)) return true;
		}
		return false;
	}

	private boolean isPlant(ServerPlayer player, BlockPos at) {
		BlockState state = known(player, at);
		return state != null && blockId(state).equals(plant.block);
	}

	private boolean seenOther(ServerPlayer player, BlockPos at) {
		return known(player, at) != null && !isPlant(player, at);
	}

	/** A melon on flat ground hides what it lies on: then the ground right beside it tells. */
	private static boolean onEarth(ServerPlayer player, BlockPos at) {
		BlockState under = known(player, at.below());
		if (under != null) return PickPlan.GROUND.contains(blockId(under));
		return Direction.Plane.HORIZONTAL.stream().map(side -> known(player, at.below().relative(side)))
				.anyMatch(beside -> beside != null && PickPlan.GROUND.contains(blockId(beside)));
	}

	/** Air, or grass and the like that a hit clears; no water. */
	private static boolean clearable(BlockState state) {
		return state.isAir() || state.canBeReplaced() && state.getFluidState().isEmpty();
	}

	private static int age(BlockState state) {
		for (Property<?> property : state.getProperties()) if (property.getName().equals("age") && state.getValue(property) instanceof Integer age) return age;
		return 0;
	}

	@Override
	boolean tender() {
		return !farmland.isEmpty();
	}

	@Override
	boolean careful(ServerPlayer player, Vec3 to) {
		return player.position().distanceTo(to) <= CROUCHED_WALK && (onField(player.position()) || onField(to));
	}

	private boolean onField(Vec3 at) {
		return farmland.stream().anyMatch(cell -> Math.abs(cell.getY() - at.y) <= 2.0D
				&& Math.abs(cell.getX() + 0.5D - at.x) <= FIELD_EDGE + 0.5D && Math.abs(cell.getZ() + 0.5D - at.z) <= FIELD_EDGE + 0.5D);
	}

	@Override
	TickResult next(ServerPlayer player, long now) {
		if (cut != null) {
			if (player.tickCount < cutAt + FALL_TICKS + FALL_TICKS_PER_BLOCK * tall) return running();
			for (int up = 0; up <= tall + 1; up += 2) witness(player, cut.above(up), lay);
			cut = null;
			scan(player);
		}
		if (wanted < 0) wanted = !patch ? asked : asked > 0 ? asked : !standing.isEmpty() ? standing.size() : Math.min(STARTER_PLANTS, bag(player));
		boolean enough = full || !patch && gained(player) + lying(player) >= (asked > 0 ? asked : SOME);
		BlockPos at = enough ? null : nearest(player, ready);
		if ((at == null || !within(player, at) && drops.size() >= 8) && collectDrops(player, now)) return running();
		if (at != null) return plant.way == Way.BUSH ? click(player, at, now) : cut(player, at, now);
		if (patch && standing.size() < wanted) return grow(player, now);
		if (!patch && asked > gained(player)) shortOf("NOTHING_TO_FARM", "no more grown " + plant.label() + " seen");
		return null;
	}

	private static BlockPos nearest(ServerPlayer player, Collection<BlockPos> cells, Set<Object> without) {
		Vec3 feet = player.position();
		return cells.stream().filter(at -> !without.contains(at)).min(Comparator.comparingDouble(at -> Vec3.atBottomCenterOf(at).distanceToSqr(feet))).orElse(null);
	}

	private BlockPos nearest(ServerPlayer player, Collection<BlockPos> cells) {
		return nearest(player, cells, skipped.keySet());
	}

	private TickResult cut(ServerPlayer player, BlockPos at, long now) {
		TickResult first = comeCloser(player, at, at, null, now);
		if (first == null) first = check(player, at);
		if (first != null) return first;
		remember(player, at);
		return startBreak(player, at, now);
	}

	/** Null while the plant is seen as it was and there is room for what it gives. */
	private TickResult check(ServerPlayer player, BlockPos at) {
		scan(player);
		// Cut, picked or eaten by somebody else since it was seen.
		if (!ready.contains(at)) return running();
		ItemStack gives = new ItemStack(BuiltInRegistries.ITEM.getValue(Identifier.parse(plant.item)));
		if (player.isCreative() || InventoryRoom.canTake(player, gives)) return null;
		if (asked > 0 || picked == 0) return stop(player, "INVENTORY_FULL", "No room for " + plant.item + "; put things in a chest first");
		// No number was asked for: a full bag is enough.
		full = true;
		drops.clear();
		return running();
	}

	/** What lies round the plant already is not what this cut gives. */
	private void remember(ServerPlayer player, BlockPos at) {
		tall = 0;
		while (plant.way == Way.STALK && isPlant(player, at.above(tall + 1))) tall++;
		lay = new HashSet<>();
		for (int up = 0; up <= tall + 1; up += 2) itemsNear(player, at.above(up)).forEach(item -> lay.add(item.getUUID()));
		lay.removeAll(drops);
	}

	@Override
	void broke(ServerPlayer player, BlockPos at) {
		if (!ready.remove(at)) return;
		if (plant.way == Way.FRUIT) standing.remove(at);
		pickedOne(player, at);
	}

	private void pickedOne(ServerPlayer player, BlockPos at) {
		picked++;
		cut = at;
		cutAt = player.tickCount;
		// With this one gone, those behind it may be in sight.
		for (BlockPos hidden : ready) if (skipped.remove(hidden, OUT_OF_SIGHT)) reached(hidden);
	}

	/** One right click empties the bush; it is never walked into. */
	private TickResult click(ServerPlayer player, BlockPos at, long now) {
		// Bone meal in the hand would be spent on the bush.
		if (item("minecraft:bone_meal").test(player.getMainHandItem()) && !freeHand(player)) {
			skip(at, "bone meal in the hand would be spent on it");
			return running();
		}
		// One point to look at from the first tick on: turning to the bush and to its face by turns never comes to rest.
		for (Direction face : Direction.values()) {
			Vec3 aim = within(player, at) ? sight(player, at, face) : null;
			if (aim == null) continue;
			if (!readyToClick(player, aim)) return running();
			TickResult gone = check(player, at);
			if (gone != null) return gone;
			remember(player, at);
			String refused = click(player, at, face);
			if (age(player.level().getBlockState(at)) >= BUSH_RIPE_AGE) {
				skip(at, refused == null ? "it gave no berries" : refused);
				return running();
			}
			ready.remove(at);
			pickedOne(player, at);
			return running();
		}
		TickResult closer = comeCloser(player, at, at, null, now);
		if (closer != null) return closer;
		skip(at, OUT_OF_SIGHT);
		return running();
	}

	private static boolean freeHand(ServerPlayer player) {
		for (int slot = 0; slot < 9; slot++) {
			if (item("minecraft:bone_meal").test(player.getInventory().getItem(slot))) continue;
			player.getInventory().setSelectedSlot(slot);
			return true;
		}
		return false;
	}

	/** One more plant on soil beside water. */
	private TickResult grow(ServerPlayer player, long now) {
		shortCode = null;
		if (bag(player) == 0) return shortOf("NO_SEEDS", "no " + plant.label() + " left to plant");
		BlockPos bank = nearest(player, banks);
		if (bank == null) return shortOf("NO_SOIL", "no more open grass, dirt or sand seen right beside water, where " + plant.label() + " grows");
		BlockPos at = bank.above();
		BlockState above = known(player, at);
		if (above != null && !above.isAir()) {
			if (!clearable(above) || skipped.containsKey(at)) {
				skip(bank, "something stands on it");
				return running();
			}
			TickResult closer = comeCloser(player, at, at, null, now);
			return closer != null ? closer : startBreak(player, at, now);
		}
		TickResult closer = comeCloser(player, at, bank, Direction.UP, now);
		if (closer != null) return closer;
		if (!hold(player, item(plant.item))) {
			skip(bank, "no " + plant.label() + " in hand");
			return running();
		}
		if (!readyToClick(player, sight(player, bank, Direction.UP))) return running();
		String refused = click(player, bank, Direction.UP);
		if (blockId(player.level().getBlockState(at)).equals(plant.block)) {
			planted++;
			banks.remove(bank);
			standing.add(at);
		} else skip(bank, refused == null ? "it did not take the " + plant.label() : refused);
		return running();
	}

	private TickResult shortOf(String code, String why) {
		shortCode = code;
		shortWhy = why;
		return null;
	}

	/** A melon broken with silk touch comes whole. */
	private Predicate<ItemStack> gives() {
		return stack -> itemId(stack).equals(plant.item) || itemId(stack).equals(plant.block);
	}

	private int bag(ServerPlayer player) {
		return carried(player, gives());
	}

	/** What the bag gained, with what was planted out of it. */
	private int gained(ServerPlayer player) {
		return before < 0 ? 0 : Math.max(0, bag(player) + planted - before);
	}

	private int lying(ServerPlayer player) {
		return drops.stream().map(id -> player.level().getEntity(id)).filter(Objects::nonNull)
				.mapToInt(entity -> entity instanceof net.minecraft.world.entity.item.ItemEntity item && item.isAlive() && gives().test(item.getItem()) ? item.getItem().getCount() : 0).sum();
	}

	@Override
	double progress() {
		if (patch) return wanted <= 0 ? 0.0D : Math.min(1.0D, (double) standing.size() / wanted);
		return asked == 0 ? ready.isEmpty() ? 1.0D : (double) picked / (picked + ready.size()) : Math.min(1.0D, (double) picked / asked);
	}

	@Override
	boolean wantsMore(ServerPlayer player) {
		if (patch) return "NO_SOIL".equals(shortCode) && standing.size() < wanted || wanted == 0 && standing.isEmpty();
		return asked > 0 ? gained(player) < asked : picked == 0;
	}

	@Override
	TickResult finish(ServerPlayer player, long now) {
		int got = gained(player);
		String text = facts(player) + String.format(Locale.ROOT, " in %.0f s", seconds(now)) + (full ? "; no room for more" : "")
				+ (!patch && asked == 0 && !ready.isEmpty() ? "; " + ready.size() + " more ready here" : "") + again() + leftAlone();
		if (patch) {
			if (picked == 0 && planted == 0 && standing.size() >= Math.max(1, asked)) return TickResult.succeeded("NOTHING_RIPE", standing.size() + " " + plant.label()
					+ " stand here, none tall enough to cut yet" + again() + leftAlone());
			if (picked == 0 && planted == 0) return TickResult.failed(shortCode == null ? "NOTHING_TO_FARM" : shortCode, shortWhy == null
					? "No " + plant.label() + " seen within " + radius + " blocks of " + cell(center) + " and none carried to plant" : shortWhy + leftAlone(), 0.0D);
			if (standing.size() < asked) return TickResult.failed(shortCode == null ? "NO_SOIL" : shortCode, "Only " + standing.size() + " of " + asked + " stand: "
					+ (shortWhy == null ? "no more could be planted" : shortWhy) + "; " + text, progress());
			return TickResult.succeeded("FARM_TENDED", standing.size() < wanted && shortWhy != null ? text + "; no more planted: " + shortWhy : text);
		}
		if (got == 0) return TickResult.failed("NOTHING_TO_FARM", (picked > 0 ? "Picked from " + picked + " plant(s) but none of it was reached" : "No grown " + plant.label()
				+ " seen within " + radius + " blocks of " + cell(center)) + (standing.isEmpty() ? "" : "; " + standing.size() + " stand here, not grown yet" + again()) + leftAlone(), 0.0D);
		if (got < asked) return TickResult.failed("NOTHING_TO_FARM", "Only " + got + " of " + asked + ": no more grown " + plant.label() + " seen; " + text, progress());
		return TickResult.succeeded("FARM_TENDED", text);
	}

	private String again() {
		if (standing.isEmpty() || plant.way == Way.FRUIT) return "";
		return String.format(Locale.ROOT, "; %d still stand at %s and give again in about %.0f min, growing only while a player stays near", standing.size(),
				cell(standing.stream().min(Comparator.comparingDouble(at -> at.distSqr(center))).orElseThrow()), plant.minutes);
	}

	@Override
	String facts(ServerPlayer player) {
		List<String> rows = new ArrayList<>();
		if (picked > 0) rows.add("picked " + gained(player) + " " + plant.item.replace("minecraft:", "") + " from " + picked + " plant(s)");
		if (planted > 0) rows.add("planted " + planted);
		return String.join(", ", rows);
	}
}
