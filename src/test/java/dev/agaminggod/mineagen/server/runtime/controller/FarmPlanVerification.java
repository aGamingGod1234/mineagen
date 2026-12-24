package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.runtime.controller.FarmPlan.Crop;
import dev.agaminggod.mineagen.server.runtime.controller.FarmPlan.Job;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

/** farm's choices: the words players use, which soil water reaches, where to till next, and growing times. */
public final class FarmPlanVerification {
	private static int assertions;

	private FarmPlanVerification() {
	}

	public static void main(String[] arguments) {
		System.out.println("PASS: " + verify() + " farm plan assertions");
	}

	public static int verify() {
		assertions = 0;
		verifyNames();
		verifyPicks();
		verifyWater();
		verifyNextSoil();
		verifyGrowth();
		verifySpacing();
		verifyLookout();
		return assertions;
	}

	private static void verifyNames() {
		for (String word : List.of("wheat", "minecraft:wheat", "wheat_seeds", "Wheat Seeds")) check(FarmPlan.crop(word) == Crop.WHEAT, word + " is wheat");
		for (String word : List.of("carrot", "carrots", "minecraft:carrot")) check(FarmPlan.crop(word) == Crop.CARROTS, word + " is carrots");
		for (String word : List.of("potato", "potatoes")) check(FarmPlan.crop(word) == Crop.POTATOES, word + " is potatoes");
		for (String word : List.of("beetroot", "beetroots", "beetroot_seeds")) check(FarmPlan.crop(word) == Crop.BEETROOTS, word + " is beetroots");
		check(FarmPlan.crop("nether wart") == Crop.NETHER_WART, "nether wart by its spoken name");
		check(FarmPlan.crop("diamond") == null && FarmPlan.crop(null) == null, "no crop for other words");
		check("minecraft:cow".equals(FarmPlan.animal("cows")) && "minecraft:sheep".equals(FarmPlan.animal("sheep")), "animals in singular and plural");
		check(FarmPlan.animal("zombie") == null, "a zombie is not farmed");
		for (String word : List.of("oak", "oak_log", "oak_sapling", "oak trees")) check("oak".equals(FarmPlan.species(word)), word + " is oak");
		check(FarmPlan.species("dark_oak") == null, "a tree that needs four saplings is refused");
		check(FarmPlan.knows(Job.SHEAR, "sheep") && !FarmPlan.knows(Job.SHEAR, "cow"), "only sheep are shorn");
		check(FarmPlan.knows(Job.MILK, "goat") && !FarmPlan.knows(Job.MILK, "pig") && !FarmPlan.knows(Job.MILK, "zombie"), "who gives milk");
		for (Job job : Job.values()) check(FarmPlan.knows(job, null) && Job.parse(job.wireName()) == job, job + " needs no name and keeps its own");
		check(Job.parse("fishing") == null, "an unknown job");
	}

	private static void verifyPicks() {
		for (String word : List.of("sugar_cane", "sugar cane", "Sugarcane", "canes", "minecraft:sugar_cane")) check(PickPlan.plant(word) == PickPlan.Plant.SUGAR_CANE, word + " is sugar cane");
		for (String word : List.of("sweet_berries", "berries", "sweet berry", "minecraft:sweet_berry_bush")) check(PickPlan.plant(word) == PickPlan.Plant.SWEET_BERRIES, word + " are sweet berries");
		check(PickPlan.plant("melons") == PickPlan.Plant.MELON && PickPlan.plant("melon_slices") == PickPlan.Plant.MELON, "melons by fruit and slice");
		check(PickPlan.plant("pumpkins") == PickPlan.Plant.PUMPKIN && PickPlan.plant("bamboo") == PickPlan.Plant.BAMBOO, "pumpkins and bamboo");
		for (String word : List.of("wheat", "oak_log", "carved_pumpkin", "cactus", "")) check(PickPlan.plant(word) == null, word + " is not picked");
		check(PickPlan.plant(null) == null && !FarmPlan.knows(Job.PICK, "wheat"), "pick needs one of its own plants");
		check(Math.abs(PickPlan.Plant.SUGAR_CANE.minutes - 18.2D) < 0.1D, "sugar cane grows one block in about 18 minutes");
		check(!PickPlan.GROUND.contains("minecraft:oak_planks") && !PickPlan.CANE_SOIL.contains("minecraft:farmland"), "decoration is left, cane does not stand on farmland");
	}

	private static void verifyWater() {
		BlockPos water = new BlockPos(0, 64, 0);
		check(FarmPlan.wets(water, new BlockPos(4, 64, -4)), "four away on both sides is wet");
		check(!FarmPlan.wets(water, new BlockPos(5, 64, 0)), "five away is dry");
		check(FarmPlan.wets(water, new BlockPos(1, 63, 0)), "water one higher wets");
		check(!FarmPlan.wets(water, new BlockPos(1, 65, 0)), "water below does not");
		check(!FarmPlan.wets(water, new BlockPos(1, 62, 0)), "water two higher does not");
	}

	private static void verifyNextSoil() {
		Set<BlockPos> water = Set.of(new BlockPos(0, 64, 0));
		BlockPos near = new BlockPos(1, 64, 0), far = new BlockPos(3, 64, 0), dry = new BlockPos(9, 64, 0);
		BlockPos body = new BlockPos(9, 65, 0);
		check(near.equals(FarmPlan.nextSoil(List.of(dry, far, near), water, at -> false, body)), "a new field begins beside the water");
		check(far.equals(FarmPlan.nextSoil(List.of(dry, far, near), water, new BlockPos(4, 64, 0)::equals, body)), "a field stays one piece");
		check(FarmPlan.nextSoil(List.of(dry), water, at -> false, body) == null, "dry soil is never tilled");
	}

	private static void verifyGrowth() {
		double open = FarmPlan.growthSpeed((dx, dz) -> 3, false);
		check(open == 10.0D, "wet soil all round grows at vanilla's best, 10: " + open);
		check(FarmPlan.growthSpeed((dx, dz) -> dx == 0 && dz == 0 ? 1 : 0, false) == 2.0D, "one dry plot alone");
		check(FarmPlan.growthSpeed((dx, dz) -> 3, true) == 5.0D, "a full field of one crop grows at half speed");
		double best = FarmPlan.minutesToRipe(Crop.WHEAT, 7, 10.0D);
		check(best > 23.0D && best < 25.0D, "wheat takes about 24 minutes at best: " + best);
		check(FarmPlan.minutesToRipe(Crop.WHEAT, 7, 5.0D) == best * 2.0D, "and twice that in a full field");
		check(FarmPlan.minutesToRipe(Crop.WHEAT, 0, 5.0D) == 0.0D, "ripe is ripe");
		double wart = FarmPlan.minutesToRipe(Crop.NETHER_WART, 3, 1.0D);
		check(wart > 33.0D && wart < 35.0D, "nether wart takes about 34 minutes: " + wart);
	}

	private static void verifySpacing() {
		List<BlockPos> trees = List.of(new BlockPos(0, 65, 0));
		check(!FarmPlan.spaced(new BlockPos(4, 64, 4), trees), "too close to a tree");
		check(FarmPlan.spaced(new BlockPos(5, 64, 0), trees), "five to the side is enough");
	}

	private static void verifyLookout() {
		Vec3 body = new Vec3(0.5D, 64.0D, 0.5D);
		BlockPos close = new BlockPos(2, 64, 0), east = new BlockPos(6, 64, 0), west = new BlockPos(-8, 64, 0);
		List<BlockPos> spots = List.of(west, close, east);
		check(east.equals(FarmPlan.lookout(spots, List.of(body), 6.0D, body, at -> true)), "the nearest spot far enough from the last look");
		check(west.equals(FarmPlan.lookout(spots, List.of(body), 6.0D, body, at -> !at.equals(east))), "only where the body can stand");
		check(FarmPlan.lookout(spots, List.of(body, Vec3.atBottomCenterOf(east), Vec3.atBottomCenterOf(west)), 6.0D, body, at -> true) == null, "then there is no new place left");
	}

	private static void check(boolean condition, String message) {
		assertions++;
		if (!condition) throw new AssertionError(message);
	}
}
