package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.server.runtime.InventoryRoom;
import dev.agaminggod.mineagen.server.runtime.TargetSightline;
import dev.agaminggod.mineagen.server.runtime.controller.FarmPlan.Crop;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FarmlandBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

/**
 * farm job crops: tends a field as a player does. Ripe plants are cut and planted again, empty farmland is planted, and
 * a field smaller than asked for grows: seeds from grass, wet soil tilled, a water bucket poured where no water is near.
 */
public final class ServerFarmController extends ServerChoreController {
	private static final int UP = 4, DOWN = 4;
	/** A field begun from nothing with no number asked for. */
	private static final int STARTER_PLOTS = 8;
	private static final int MOST_PLOTS = 64;
	/** Grass cut at most for seeds; one in eight drops some. */
	private static final int MOST_GRASS = 96;
	private static final int LIGHT_TO_GROW = 9;
	/** Holes dug for water at most: one wets up to 80 plots. */
	private static final int MOST_HOLES = 2;
	/** This near the field the body goes crouched, on walks this short. */
	private static final int FIELD_EDGE = 2, CROUCHED_WALK = 8;
	private static final Set<String> SEED_GRASS = Set.of("minecraft:short_grass", "minecraft:fern", "minecraft:tall_grass", "minecraft:large_fern");
	private static final Set<String> TILLABLE = Set.of("minecraft:grass_block", "minecraft:dirt");
	private static final Set<String> STEMS = Set.of("minecraft:melon_stem", "minecraft:pumpkin_stem", "minecraft:attached_melon_stem", "minecraft:attached_pumpkin_stem");
	private static final Set<String> FRUIT_STEMS = Set.of("minecraft:attached_melon_stem", "minecraft:attached_pumpkin_stem");

	/** What most of the ground is made of, passed over without a look at its name. */
	private static final Set<net.minecraft.world.level.block.Block> COMMON = Set.of(Blocks.STONE, Blocks.DEEPSLATE, Blocks.SAND, Blocks.GRAVEL, Blocks.NETHERRACK);

	private final Crop wantedCrop;
	private final int asked;
	/** The field as last seen: plants by their cell, and by the soil's cell empty farmland and soil that could be tilled. */
	private final Map<BlockPos, BlockState> plants = new HashMap<>();
	private final Set<BlockPos> beds = new HashSet<>();
	private final Set<BlockPos> soils = new HashSet<>();
	private final Set<BlockPos> water = new HashSet<>();
	private final Set<BlockPos> grass = new HashSet<>();
	/** Melons and pumpkins on their stems, and sugar cane above its root: cut, never planted again. */
	private final Set<BlockPos> fruit = new HashSet<>();
	/** What grew in a bed before this job cut it. */
	private final Map<BlockPos, Crop> grew = new HashMap<>();
	private final Map<String, Integer> harvested = new TreeMap<>();
	private int planted, tilled, grassCut, wanted = -1;
	private BlockPos hole;
	private boolean poured;
	/** Why no more water is poured. */
	private String pourFailed;
	private final Set<BlockPos> wells = new java.util.LinkedHashSet<>();
	private Crop sown;
	private int sownAt = -1;
	/** Why the field did not grow to the asked size; its code and its words. */
	private String shortCode, shortWhy;

	public ServerFarmController(String what, Integer count, BlockPos at, int radius, long timeoutMs, long now, FarmJobs.Hands hands) {
		super(at, radius, timeoutMs, now, hands);
		this.wantedCrop = FarmPlan.crop(what);
		this.asked = count == null ? 0 : Math.min(MOST_PLOTS, count);
	}

	@Override
	void scan(ServerPlayer player) {
		var level = player.level();
		BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
		for (int x = center.getX() - radius; x <= center.getX() + radius; x++) for (int z = center.getZ() - radius; z <= center.getZ() + radius; z++) {
			if (!level.hasChunk(x >> 4, z >> 4)) continue;
			for (int y = center.getY() - DOWN; y <= center.getY() + UP; y++) {
				cursor.set(x, y, z);
				BlockState live = level.getBlockState(cursor);
				// The live block only saves sight checks on cells no farmer cares about; what counts is what was seen.
				if (live.isAir() && !remembered(cursor)) continue;
				if (!live.isAir() && !matters(live, level.getBlockState(cursor.above())) && !remembered(cursor)) continue;
				BlockPos at = cursor.immutable();
				BlockState seen = known(player, at);
				if (seen != null) take(player, at, seen);
			}
		}
	}

	private boolean remembered(BlockPos at) {
		return plants.containsKey(at) || beds.contains(at) || soils.contains(at) || water.contains(at) || grass.contains(at) || fruit.contains(at);
	}

	private boolean matters(BlockState state, BlockState above) {
		if (COMMON.contains(state.getBlock())) return false;
		String id = blockId(state);
		if (Crop.ofBlock(id) != null || SEED_GRASS.contains(id) || id.equals("minecraft:sugar_cane") || id.equals("minecraft:melon")
				|| id.equals("minecraft:pumpkin") || state.getFluidState().is(FluidTags.WATER)) return true;
		return (state.is(Blocks.FARMLAND) || TILLABLE.contains(id) || state.is(Blocks.SOUL_SAND)) && clearable(above);
	}

	private void take(ServerPlayer player, BlockPos at, BlockState seen) {
		boolean soil = seen.is(Blocks.FARMLAND) || seen.is(Blocks.SOUL_SAND) || TILLABLE.contains(blockId(seen));
		BlockState above = soil ? known(player, at.above()) : null;
		// Soil whose top is out of sight stays as it was last seen.
		if (soil && above == null) return;
		plants.remove(at);
		beds.remove(at);
		soils.remove(at);
		water.remove(at);
		grass.remove(at);
		fruit.remove(at);
		String id = blockId(seen);
		if (Crop.ofBlock(id) != null) plants.put(at, seen);
		else if (SEED_GRASS.contains(id)) grass.add(at);
		else if (seen.getFluidState().is(FluidTags.WATER)) water.add(at);
		else if (id.equals("minecraft:sugar_cane")) {
			if (is(player, at.below(), "minecraft:sugar_cane") && !is(player, at.below(2), "minecraft:sugar_cane")) fruit.add(at);
		} else if (id.equals("minecraft:melon") || id.equals("minecraft:pumpkin")) {
			for (Direction side : Direction.Plane.HORIZONTAL) {
				BlockState stem = known(player, at.relative(side));
				if (stem != null && FRUIT_STEMS.contains(blockId(stem))) fruit.add(at);
			}
		} else if (soil && clearable(above) && (grew.containsKey(at) || !besideStem(player, at))) {
			if (seen.is(Blocks.FARMLAND) || seen.is(Blocks.SOUL_SAND) && (wantedCrop == Crop.NETHER_WART || grew.get(at) == Crop.NETHER_WART)) beds.add(at);
			else if (!seen.is(Blocks.SOUL_SAND)) soils.add(at);
		}
	}

	/** A melon or pumpkin grows onto the open ground beside its stem: that ground stays free. */
	private static boolean besideStem(ServerPlayer player, BlockPos soil) {
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockState stem = known(player, soil.above().relative(side));
			if (stem != null && STEMS.contains(blockId(stem))) return true;
		}
		return false;
	}

	@Override
	boolean tender() {
		return true;
	}

	@Override
	boolean careful(ServerPlayer player, Vec3 to) {
		return player.position().distanceTo(to) <= CROUCHED_WALK && (onField(player.position()) || onField(to));
	}

	private boolean onField(Vec3 at) {
		return java.util.stream.Stream.concat(plants.keySet().stream(), beds.stream()).anyMatch(cell -> Math.abs(cell.getY() - at.y) <= 2.0D
				&& Math.abs(cell.getX() + 0.5D - at.x) <= FIELD_EDGE + 0.5D && Math.abs(cell.getZ() + 0.5D - at.z) <= FIELD_EDGE + 0.5D);
	}

	private static boolean is(ServerPlayer player, BlockPos at, String id) {
		BlockState state = known(player, at);
		return state != null && blockId(state).equals(id);
	}

	/** Air, or grass and the like that a click or a hit clears; flowers stay. */
	private static boolean clearable(BlockState above) {
		return above.isAir() || above.canBeReplaced() && above.getFluidState().isEmpty();
	}

	@Override
	TickResult next(ServerPlayer player, long now) {
		if (wanted < 0) {
			int field = field();
			// With no number a field that is there keeps its size, and a new one is only begun for a named crop.
			wanted = asked > 0 ? asked : field > 0 || wantedCrop == null ? field
					: Math.min(MOST_PLOTS, Math.max(STARTER_PLOTS, carried(player, item(wantedCrop.seed))));
		}
		List<BlockPos> todo = new ArrayList<>();
		for (var plant : plants.entrySet()) if (ripe(plant.getValue()) && mine(Crop.ofBlock(blockId(plant.getValue())))) todo.add(plant.getKey());
		if (wantedCrop == null) todo.addAll(fruit);
		// The plant's own cell stands for an empty bed too, so cutting and planting go by the same distance.
		for (BlockPos bed : beds) if (seedFor(player, bed) != null) todo.add(bed.above());
		BlockPos at = nearest(player, todo);
		boolean seedsLieThere = !drops.isEmpty() && beds.stream().anyMatch(bed -> !skipped.containsKey(bed) && seedFor(player, bed) == null);
		if (at == null || !within(player, at) && (seedsLieThere || drops.size() >= 8)) {
			if (collectDrops(player, now)) return running();
		}
		if (at != null) {
			if (plants.containsKey(at) || fruit.contains(at)) return harvest(player, at, now);
			return plant(player, at.below(), now);
		}
		return growing() < wanted ? grow(player, now) : null;
	}

	private int growing() {
		return (int) plants.values().stream().filter(state -> mine(Crop.ofBlock(blockId(state)))).count();
	}

	/** Plants and empty beds: the plots there are. */
	private int field() {
		return growing() + beds.size();
	}

	private boolean mine(Crop crop) {
		return wantedCrop == null || crop == wantedCrop;
	}

	private BlockPos nearest(ServerPlayer player, Collection<BlockPos> cells) {
		Vec3 feet = player.position();
		return cells.stream().filter(at -> !skipped.containsKey(at) && !skipped.containsKey(at.below()))
				.min(Comparator.comparingDouble(at -> Vec3.atBottomCenterOf(at).distanceToSqr(feet))).orElse(null);
	}

	private static boolean within(ServerPlayer player, BlockPos at) {
		return VeinPlan.reachable(player.getEyePosition(), at, player.blockInteractionRange());
	}

	private TickResult harvest(ServerPlayer player, BlockPos at, long now) {
		BlockState plant = known(player, at);
		if (plant != null && plant.isAir()) {
			plants.remove(at);
			fruit.remove(at);
			return running();
		}
		TickResult closer = comeCloser(player, at, at, null, now);
		if (closer != null) return closer;
		plant = known(player, at);
		Crop crop = plant == null ? null : Crop.ofBlock(blockId(plant));
		// Grown over or cut by somebody else since it was seen ripe.
		if (plant == null || crop != null && !ripe(plant)) {
			scan(player);
			if (plants.containsKey(at) && ripe(plants.get(at)) || fruit.contains(at)) skip(at, "not in sight");
			return running();
		}
		String gives = crop == null ? blockId(plant).equals("minecraft:melon") ? "minecraft:melon_slice" : blockId(plant)
				: crop == Crop.WHEAT ? "minecraft:wheat" : crop == Crop.BEETROOTS ? "minecraft:beetroot" : crop.seed;
		if (!player.isCreative() && !InventoryRoom.canTake(player, stack(gives)))
			return stop(player, "INVENTORY_FULL", "No room for " + gives + "; put things in a chest first");
		return startBreak(player, at, now);
	}

	@Override
	void broke(ServerPlayer player, BlockPos at) {
		BlockState plant = plants.remove(at);
		Crop crop = plant == null ? null : Crop.ofBlock(blockId(plant));
		if (crop != null) {
			harvested.merge(crop.block, 1, Integer::sum);
			grew.put(at.below(), crop);
			beds.add(at.below());
		} else if (fruit.remove(at)) {
			harvested.merge("melons, pumpkins or cane", 1, Integer::sum);
		} else if (grass.remove(at)) {
			grassCut++;
		} else if (at.equals(hole)) {
			soils.remove(at);
			// The dirt lies in the hole: water first.
			drops.clear();
		}
	}

	private TickResult plant(ServerPlayer player, BlockPos bed, long now) {
		BlockState soil = known(player, bed);
		if (soil != null && !soil.is(Blocks.FARMLAND) && !soil.is(Blocks.SOUL_SAND)) {
			// Trampled or dug away since.
			beds.remove(bed);
			return running();
		}
		TickResult cleared = clearAbove(player, bed, now);
		if (cleared != null) return cleared;
		TickResult closer = comeCloser(player, bed.above(), bed, Direction.UP, now);
		if (closer != null) return closer;
		Crop crop = seedFor(player, bed);
		if (crop == null || !hold(player, item(crop.seed))) {
			skip(bed, "no seeds in hand");
			return running();
		}
		if (!readyToClick(player, sight(player, bed, Direction.UP))) return running();
		String refused = click(player, bed, Direction.UP);
		BlockState now0 = player.level().getBlockState(bed.above());
		if (blockId(now0).equals(crop.block)) {
			planted++;
			beds.remove(bed);
			plants.put(bed.above(), now0);
		} else {
			int light = player.level().getRawBrightness(bed.above(), 0);
			skip(bed, light < LIGHT_TO_GROW ? "too dark to plant, light " + light : refused == null ? "it did not take the seed" : refused);
		}
		return running();
	}

	/** A field smaller than wanted: seeds first, then water, then one more plot tilled. */
	private TickResult grow(ServerPlayer player, long now) {
		shortCode = null;
		int missing = wanted - growing();
		Crop crop = wantedCrop != null ? wantedCrop : fieldCrop(player, false);
		if (crop == null) crop = mostHeld(player);
		if (crop == null) crop = Crop.WHEAT;
		int seeds = carried(player, item(crop.seed));
		if (seeds < missing && crop == Crop.WHEAT && grassCut < MOST_GRASS) {
			TickResult cutting = cutGrass(player, now);
			if (cutting != null) return cutting;
		}
		if (seeds == 0) return shortOf("NO_SEEDS", "no " + crop.seed + " to plant" + (crop == Crop.WHEAT ? " and no more grass seen to cut for them" : ""));
		if (field() >= wanted) return shortOf("NO_SOIL", beds.size() + " tilled plot(s) could not be planted");
		if (!crop.onFarmland()) return shortOf("NO_SOIL", "no more open soul sand seen");
		if (slotOf(player, stack -> stack.is(ItemTags.HOES)) < 0) return shortOf("NO_HOE", "no hoe to till with (2 sticks and 2 planks or cobblestone at a table)");
		Set<BlockPos> open = new HashSet<>(soils);
		open.removeIf(at -> skipped.containsKey(at) || at.equals(hole));
		if (hole != null && !poured) return pour(player, now);
		BlockPos soil = FarmPlan.nextSoil(open, water, at -> beds.contains(at) || plants.containsKey(at.above()), player.blockPosition());
		if (soil != null) return till(player, soil, now);
		if (open.isEmpty()) return shortOf("NO_SOIL", "no open grass or dirt seen to till");
		if (pourFailed != null) return shortOf("NO_WATER", pourFailed);
		if (wells.size() >= MOST_HOLES) return shortOf("NO_WATER", "no more open soil within 4 blocks of the water poured");
		if (!hasWaterBucket(player)) return shortOf("NO_WATER", water.isEmpty() ? "no water seen within " + radius
				+ " blocks and no water bucket carried; farmland needs water within 4 blocks" : "no more open soil within 4 blocks of the water seen; a water bucket would make more");
		return dig(player, open, now);
	}

	private TickResult shortOf(String code, String why) {
		shortCode = code;
		shortWhy = why;
		return null;
	}

	private TickResult cutGrass(ServerPlayer player, long now) {
		BlockPos at = nearest(player, grass);
		if (at == null) return null;
		TickResult closer = comeCloser(player, at, at, null, now);
		return closer != null ? closer : startBreak(player, at, now);
	}

	private TickResult till(ServerPlayer player, BlockPos soil, long now) {
		TickResult cleared = clearAbove(player, soil, now);
		if (cleared != null) return cleared;
		TickResult closer = comeCloser(player, soil.above(), soil, Direction.UP, now);
		if (closer != null) return closer;
		if (!hold(player, stack -> stack.is(ItemTags.HOES))) {
			skip(soil, "the hoe could not be taken in hand");
			return running();
		}
		if (!readyToClick(player, sight(player, soil, Direction.UP))) return running();
		String refused = click(player, soil, Direction.UP);
		soils.remove(soil);
		if (player.level().getBlockState(soil).is(Blocks.FARMLAND)) {
			tilled++;
			beds.add(soil);
		} else skip(soil, refused == null ? "it did not turn into farmland" : refused);
		return running();
	}

	/** One soil block out where it wets the most soil and its own sides hold the water. */
	private TickResult dig(ServerPlayer player, Set<BlockPos> open, long now) {
		BlockPos best = null;
		long most = 0;
		for (BlockPos at : open) {
			if (VeinPlan.underBody(player.getBoundingBox(), at) || !holds(player, at)) continue;
			long near = open.stream().filter(soil -> FarmPlan.wets(at, soil)).count();
			if (near > most || near == most && best != null && at.distSqr(player.blockPosition()) < best.distSqr(player.blockPosition())) {
				best = at;
				most = near;
			}
		}
		if (best == null) return shortOf("NO_WATER", "no level spot seen that would hold the water from the bucket");
		TickResult cleared = clearAbove(player, best, now);
		if (cleared != null) return cleared;
		TickResult closer = comeCloser(player, best.above(), best, null, now);
		if (closer != null) return closer;
		// Walking up to it can end on top of it.
		if (VeinPlan.underBody(player.getBoundingBox(), best)) {
			skip(best, "the body stands on it");
			return running();
		}
		hole = best;
		poured = false;
		return startBreak(player, best, now);
	}

	private static boolean holds(ServerPlayer player, BlockPos at) {
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockState wall = known(player, at.relative(side));
			if (wall == null || !wall.isFaceSturdy(player.level(), at.relative(side), side.getOpposite())) return false;
		}
		return true;
	}

	private TickResult pour(ServerPlayer player, long now) {
		BlockPos floor = hole.below();
		if (skipped.containsKey(hole) || skipped.containsKey(floor)) {
			poured = true;
			pourFailed = "the hole at " + cell(hole) + " could not be filled: " + skipped.getOrDefault(hole, skipped.get(floor));
			return shortOf("NO_WATER", pourFailed);
		}
		TickResult closer = comeCloser(player, hole, floor, Direction.UP, now);
		if (closer != null) return closer;
		BlockState bottom = known(player, floor);
		if (bottom == null || !bottom.isFaceSturdy(player.level(), floor, Direction.UP)) {
			skip(hole, "no firm floor under it");
			return running();
		}
		if (!hold(player, item("minecraft:water_bucket"))) {
			skip(hole, "no water bucket in hand");
			return running();
		}
		if (!readyToClick(player, sight(player, floor, Direction.UP))) return running();
		String refused = click(player, floor, Direction.UP);
		if (player.level().getFluidState(hole).is(FluidTags.WATER)) {
			water.add(hole);
			wells.add(hole);
			poured = true;
		} else skip(hole, refused == null ? "the water did not stay" : refused);
		return running();
	}

	private static boolean hasWaterBucket(ServerPlayer player) {
		return slotOf(player, item("minecraft:water_bucket")) >= 0;
	}

	/** Breaks grass standing on the soil; null once the cell above is open. */
	private TickResult clearAbove(ServerPlayer player, BlockPos soil, long now) {
		BlockPos at = soil.above();
		BlockState above = known(player, at);
		if (above == null || above.isAir()) return null;
		if (!clearable(above)) {
			beds.remove(soil);
			soils.remove(soil);
			return running();
		}
		if (skipped.containsKey(at)) {
			skip(soil, "something stands on it");
			return running();
		}
		TickResult closer = comeCloser(player, at, at, null, now);
		return closer != null ? closer : startBreak(player, at, now);
	}

	/** Null once {@code aimAt} is in reach and sight, and for a break (no face) looked at; three walks, each nearer, before it is left alone. */
	private TickResult comeCloser(ServerPlayer player, BlockPos standBy, BlockPos aimAt, Direction face, long now) {
		Vec3 aim = within(player, aimAt) ? sight(player, aimAt, face) : null;
		if (aim != null) return face != null || ServerLookController.turnToward(player, aim) ? null : running();
		int tries = walksFor(aimAt);
		if (tries >= 3) {
			skip(aimAt, "not in reach and sight from beside it");
			return running();
		}
		return walkTo(player, aimAt, Vec3.atBottomCenterOf(standBy), tries == 0 ? 2.5D : tries == 1 ? 1.5D : 1.0D, now);
	}

	private static Vec3 sight(ServerPlayer player, BlockPos at, Direction face) {
		return TargetSightline.block(player.level(), CollisionContext.of(player), player.getEyePosition(), at, player.blockInteractionRange(), face);
	}

	/** One right click; the refusal's words, or null. */
	private String click(ServerPlayer player, BlockPos at, Direction face) {
		try {
			hands.useBlock(player, at, face);
			clicked(player, true);
			return null;
		} catch (AgentDomainException refused) {
			clicked(player, false);
			return refused.code();
		}
	}

	/** What to plant in a bed: what grew there, else what was asked for, else the field's own crop, else the most seeds. */
	private Crop seedFor(ServerPlayer player, BlockPos bed) {
		boolean farmland = !Blocks.SOUL_SAND.equals(player.level().getBlockState(bed).getBlock());
		Crop before = grew.get(bed);
		if (before != null && slotOf(player, item(before.seed)) >= 0) return before;
		if (wantedCrop != null) return wantedCrop.onFarmland() == farmland && slotOf(player, item(wantedCrop.seed)) >= 0 ? wantedCrop : null;
		if (!farmland) return null;
		// The cut plant's own seeds still lie there.
		if (before != null && !drops.isEmpty()) return null;
		// The same for every bed, so it is worked out once a tick.
		if (sownAt != player.tickCount) {
			Crop field = fieldCrop(player, true);
			sown = field != null ? field : mostHeld(player);
			sownAt = player.tickCount;
		}
		return sown;
	}

	/** What most of the field's plants are; {@code held}: only of those whose seeds are carried. */
	private Crop fieldCrop(ServerPlayer player, boolean held) {
		Map<Crop, Integer> field = new HashMap<>();
		for (BlockState plant : plants.values()) field.merge(Crop.ofBlock(blockId(plant)), 1, Integer::sum);
		return field.entrySet().stream().filter(row -> row.getKey().onFarmland() && (!held || slotOf(player, item(row.getKey().seed)) >= 0))
				.max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
	}

	private static Crop mostHeld(ServerPlayer player) {
		Crop best = null;
		int most = 0;
		for (Crop crop : Crop.values()) {
			int count = crop.onFarmland() ? carried(player, item(crop.seed)) : 0;
			if (count > most) {
				best = crop;
				most = count;
			}
		}
		return best;
	}

	private static ItemStack stack(String id) {
		return new ItemStack(BuiltInRegistries.ITEM.getValue(Identifier.parse(id)));
	}

	private static boolean ripe(BlockState plant) {
		Crop crop = Crop.ofBlock(blockId(plant));
		return crop != null && age(plant) >= crop.ripeAge;
	}

	private static int age(BlockState plant) {
		for (Property<?> property : plant.getProperties()) if (property.getName().equals("age") && plant.getValue(property) instanceof Integer age) return age;
		return 0;
	}

	@Override
	TickResult finish(ServerPlayer player, long now) {
		if (harvested.isEmpty() && planted == 0 && tilled == 0) {
			String did = facts(player);
			if (shortCode != null) return TickResult.failed(shortCode, capital(shortWhy) + (did.isEmpty() ? "" : "; " + did) + fieldNow(player) + leftAlone(), 0.0D);
			if (field() == 0) return TickResult.failed("NOTHING_TO_FARM", "No crops or farmland seen within " + radius + " blocks of " + cell(center)
					+ "; name a crop to start a field here" + leftAlone(), 0.0D);
			return TickResult.succeeded("NOTHING_RIPE", "Nothing to do yet" + fieldNow(player) + leftAlone());
		}
		String text = facts(player) + String.format(Locale.ROOT, " in %.0f s", seconds(now)) + fieldNow(player) + leftAlone();
		if (asked > 0 && growing() < asked)
			return TickResult.failed(shortCode == null ? "NO_SOIL" : shortCode, "Only " + growing() + " of " + asked + " plots planted: "
					+ (shortWhy == null ? "no more could be planted" : shortWhy) + "; " + text, progress());
		if (!beds.isEmpty() && shortWhy != null) text += "; left empty: " + shortWhy;
		return TickResult.succeeded("FARM_TENDED", text);
	}

	private static String capital(String text) {
		return Character.toUpperCase(text.charAt(0)) + text.substring(1);
	}

	@Override
	String facts(ServerPlayer player) {
		List<String> rows = new ArrayList<>();
		harvested.forEach((block, count) -> rows.add("harvested " + count + " " + block.replace("minecraft:", "")));
		if (planted > 0) rows.add("planted " + planted);
		if (tilled > 0) rows.add("tilled " + tilled);
		if (grassCut > 0) rows.add("cut " + grassCut + " grass for seeds");
		for (BlockPos well : wells) rows.add("poured water at " + cell(well));
		return String.join(", ", rows);
	}

	/** The field as it stands, and when it is worth coming back. */
	private String fieldNow(ServerPlayer player) {
		if (plants.isEmpty() && beds.isEmpty()) return "";
		int ripe = 0, dry = 0;
		double minutes = 0.0D;
		for (var plant : plants.entrySet()) {
			Crop crop = Crop.ofBlock(blockId(plant.getValue()));
			int stages = crop.ripeAge - age(plant.getValue());
			if (stages <= 0) {
				ripe++;
				continue;
			}
			BlockPos soil = plant.getKey().below();
			if (crop.onFarmland() && !FarmPlan.wet(water, soil) && soilValue(player, soil) < 3) dry++;
			minutes += FarmPlan.minutesToRipe(crop, stages, FarmPlan.growthSpeed((dx, dz) -> soilValue(player, soil.offset(dx, 0, dz)), crowded(plant.getKey())));
		}
		int growing = plants.size() - ripe;
		return String.format(Locale.ROOT, "; the field at %s: %d growing, %d ripe, %d empty%s%s", cell(middle()), growing, ripe, beds.size(),
				dry == 0 ? "" : ", " + dry + " without water near (slow)",
				growing == 0 ? "" : String.format(Locale.ROOT, "; ripe in about %.0f min on average, growing only while a player stays near", minutes / growing));
	}

	private BlockPos middle() {
		Collection<BlockPos> cells = plants.isEmpty() ? beds : plants.keySet();
		Vec3 sum = Vec3.ZERO;
		for (BlockPos at : cells) sum = sum.add(at.getX(), at.getY(), at.getZ());
		Vec3 mean = sum.scale(1.0D / cells.size());
		return cells.stream().min(Comparator.comparingDouble(at -> Vec3.atLowerCornerOf(at).distanceToSqr(mean))).orElse(center);
	}

	/** Vanilla's soil value for growth: 0 no farmland, 1 dry, 3 wet; water near it counts as wet, as it soon is. */
	private int soilValue(ServerPlayer player, BlockPos soil) {
		if (!beds.contains(soil) && !plants.containsKey(soil.above())) return 0;
		if (FarmPlan.wet(water, soil)) return 3;
		BlockState state = known(player, soil);
		return state != null && state.is(Blocks.FARMLAND) && state.getValue(FarmlandBlock.MOISTURE) > 0 ? 3 : 1;
	}

	private boolean crowded(BlockPos at) {
		String id = blockId(plants.get(at));
		Predicate<BlockPos> same = cell -> plants.containsKey(cell) && blockId(plants.get(cell)).equals(id);
		boolean ew = same.test(at.east()) || same.test(at.west()), ns = same.test(at.north()) || same.test(at.south());
		return ew && ns || same.test(at.north().east()) || same.test(at.north().west()) || same.test(at.south().east()) || same.test(at.south().west());
	}

	@Override
	boolean wantsMore(ServerPlayer player) {
		// Seeds only come from grass, and only wheat's.
		boolean outThere = ("NO_SOIL".equals(shortCode) || "NO_WATER".equals(shortCode)) && field() < wanted
				|| "NO_SEEDS".equals(shortCode) && grassCut < MOST_GRASS && (wantedCrop == null || wantedCrop == Crop.WHEAT);
		return outThere && pourFailed == null
				&& growing() < wanted && (asked > 0 || growing() == 0);
	}

	@Override
	double progress() {
		int done = harvested.values().stream().mapToInt(Integer::intValue).sum() + planted;
		return wanted <= 0 ? 0.0D : Math.min(0.99D, done / (double) Math.max(done + 1, wanted * 2));
	}
}
