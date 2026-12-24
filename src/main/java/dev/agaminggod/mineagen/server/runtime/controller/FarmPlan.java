package dev.agaminggod.mineagen.server.runtime.controller;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

/** farm's pure choices: which crop, which soil, what to do next, and how long growing takes (vanilla numbers). */
public final class FarmPlan {
	private FarmPlan() {
	}

	public enum Job { CROPS, BREED, SHEAR, MILK, TREES, PICK;
		public String wireName() { return name().toLowerCase(Locale.ROOT); }

		public static Job parse(String name) {
			for (Job job : values()) if (job.wireName().equals(name)) return job;
			return null;
		}
	}

	/** A field crop: its block, what plants it, the age it is ripe at and the soil it stands on. */
	public enum Crop {
		WHEAT("minecraft:wheat", "minecraft:wheat_seeds", 7, "minecraft:farmland"),
		CARROTS("minecraft:carrots", "minecraft:carrot", 7, "minecraft:farmland"),
		POTATOES("minecraft:potatoes", "minecraft:potato", 7, "minecraft:farmland"),
		BEETROOTS("minecraft:beetroots", "minecraft:beetroot_seeds", 3, "minecraft:farmland"),
		NETHER_WART("minecraft:nether_wart", "minecraft:nether_wart", 3, "minecraft:soul_sand");

		final String block, seed, soil;
		final int ripeAge;

		Crop(String block, String seed, int ripeAge, String soil) {
			this.block = block;
			this.seed = seed;
			this.ripeAge = ripeAge;
			this.soil = soil;
		}

		boolean onFarmland() { return this != NETHER_WART; }

		public static Crop ofBlock(String id) {
			for (Crop crop : values()) if (crop.block.equals(id)) return crop;
			return null;
		}
	}

	/** The crop a player means by its name, its plural, its block or its seeds; null when farm does not plant it. */
	public static Crop crop(String what) {
		if (what == null) return null;
		String name = plain(what);
		for (Crop crop : Crop.values()) {
			String block = plain(crop.block), seed = plain(crop.seed);
			if (name.equals(block) || name.equals(seed) || (name + "s").equals(block) || (name + "es").equals(block)) return crop;
		}
		return null;
	}

	/** What breeds each farm animal, for the message naming what is missing (vanilla decides what it takes). */
	static final Map<String, String> BREED_FOOD = Map.ofEntries(
			Map.entry("minecraft:cow", "wheat"), Map.entry("minecraft:mooshroom", "wheat"), Map.entry("minecraft:sheep", "wheat"),
			Map.entry("minecraft:goat", "wheat"), Map.entry("minecraft:pig", "carrots, potatoes or beetroots"),
			Map.entry("minecraft:chicken", "any seeds"), Map.entry("minecraft:rabbit", "carrots or dandelions"));

	/** The animal a player means ({@code cows}, {@code minecraft:cow}); null when farm does not keep it. */
	public static String animal(String what) {
		if (what == null) return null;
		String name = plain(what);
		for (String id : BREED_FOOD.keySet()) {
			String path = plain(id);
			if (name.equals(path) || name.equals(path + "s")) return id;
		}
		return null;
	}

	/** The tree species a player means ({@code oak}, {@code oak_log}, {@code birch_sapling}); null for any other word. */
	public static String species(String what) {
		if (what == null) return null;
		String name = plain(what);
		for (String end : List.of("_logs", "_log", "_saplings", "_sapling", "_trees", "_tree")) {
			if (name.endsWith(end)) {
				name = name.substring(0, name.length() - end.length());
				break;
			}
		}
		return SPECIES.contains(name) ? name : null;
	}

	/** Trees that grow from one sapling; dark and pale oak need four in a square and mangroves are too wide to climb. */
	static final Set<String> SPECIES = Set.of("oak", "birch", "spruce", "jungle", "acacia", "cherry");

	private static String plain(String id) {
		String name = id.trim().toLowerCase(Locale.ROOT).replace(' ', '_');
		return name.startsWith("minecraft:") ? name.substring("minecraft:".length()) : name;
	}

	/** Whether {@code what} names something this job works on; null always does. */
	public static boolean knows(Job job, String what) {
		return what == null || switch (job) {
			case CROPS -> crop(what) != null;
			case BREED -> animal(what) != null;
			case SHEAR -> "minecraft:sheep".equals(animal(what));
			case MILK -> Set.of("minecraft:cow", "minecraft:mooshroom", "minecraft:goat").contains(String.valueOf(animal(what)));
			case TREES -> species(what) != null;
			case PICK -> PickPlan.plant(what) != null;
		};
	}

	/** Water keeps farmland wet from up to 4 blocks away to the sides, level with it or one block higher. */
	static final int WATER_REACH = 4;

	static boolean wets(BlockPos water, BlockPos soil) {
		int up = water.getY() - soil.getY();
		return up >= 0 && up <= 1 && Math.abs(water.getX() - soil.getX()) <= WATER_REACH && Math.abs(water.getZ() - soil.getZ()) <= WATER_REACH;
	}

	static boolean wet(Collection<BlockPos> water, BlockPos soil) {
		for (BlockPos at : water) if (wets(at, soil)) return true;
		return false;
	}

	/** The soil to till next: beside the field first, so it stays one piece, then nearest the water, then nearest the body. */
	static BlockPos nextSoil(Collection<BlockPos> soils, Collection<BlockPos> water, Predicate<BlockPos> field, BlockPos body) {
		return soils.stream().filter(at -> wet(water, at)).min(Comparator
				.comparingInt((BlockPos at) -> besideField(at, field) ? 0 : 1)
				.thenComparingInt(at -> water.stream().filter(from -> wets(from, at)).mapToInt(from -> side(from, at)).min().orElse(99))
				.thenComparingDouble(at -> at.distSqr(body))).orElse(null);
	}

	private static boolean besideField(BlockPos at, Predicate<BlockPos> field) {
		return field.test(at.north()) || field.test(at.south()) || field.test(at.east()) || field.test(at.west());
	}

	private static int side(BlockPos a, BlockPos b) {
		return Math.max(Math.abs(a.getX() - b.getX()), Math.abs(a.getZ() - b.getZ()));
	}

	/** Mean time between random ticks on one block at the default speed of 3 per section: 4096 / 3 ticks. */
	static final double RANDOM_TICK_SECONDS = 4096.0D / 3.0D / 20.0D;

	/**
	 * CropBlock's growth speed: the soil under the plant counts 1 dry or 3 wet, the eight around it a quarter of that,
	 * halved when the same crop grows on both axes beside it or at a corner. {@code soil} gives 0, 1 or 3 per offset.
	 */
	static double growthSpeed(java.util.function.IntBinaryOperator soil, boolean crowded) {
		double speed = 1.0D;
		for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
			double add = soil.applyAsInt(dx, dz);
			speed += dx == 0 && dz == 0 ? add : add / 4.0D;
		}
		return crowded ? speed / 2.0D : speed;
	}

	/** Average minutes until ripe for a plant with {@code stages} left; it only grows while a player is around. */
	static double minutesToRipe(Crop crop, int stages, double speed) {
		if (stages <= 0) return 0.0D;
		double ticks = crop == Crop.NETHER_WART ? 10.0D : Math.floor(25.0D / speed) + 1.0D;
		// Beetroots skip one random tick in three.
		if (crop == Crop.BEETROOTS) ticks *= 1.5D;
		return stages * ticks * RANDOM_TICK_SECONDS / 60.0D;
	}

	/** The spot nearest the body that is {@code apart} from every place already looked from; {@code stands} is asked last, as it looks. */
	static BlockPos lookout(Collection<BlockPos> spots, Collection<Vec3> looked, double apart, Vec3 body, Predicate<BlockPos> stands) {
		return spots.stream().filter(at -> looked.stream().allMatch(from -> from.distanceTo(Vec3.atBottomCenterOf(at)) >= apart))
				.sorted(Comparator.comparingDouble(at -> Vec3.atBottomCenterOf(at).distanceToSqr(body))).filter(stands).findFirst().orElse(null);
	}

	/** Saplings this far apart (to each side) grow without blocking each other and leave room to walk. */
	static final int TREE_SPACING = 5;
	/** Open air a small tree needs above its sapling. */
	static final int TREE_HEADROOM = 7;

	static boolean spaced(BlockPos at, Collection<BlockPos> trees) {
		for (BlockPos tree : trees) if (side(at, tree) < TREE_SPACING) return false;
		return true;
	}
}
