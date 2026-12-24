package dev.agaminggod.mineagen.server.runtime.controller;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.Function;
import net.minecraft.core.BlockPos;

/** animal's pure choices: the words players use, what tames what, and whether an animal stands in somebody's pen. */
public final class AnimalPlan {
	private AnimalPlan() {
	}

	public enum Job { TAME, LEAD, RIDE, STAY, FOLLOW, FISH;
		public String wireName() { return name().toLowerCase(Locale.ROOT); }

		public static Job parse(String name) {
			for (Job job : values()) if (job.wireName().equals(name)) return job;
			return null;
		}
	}

	/** What a player says for an animal the game names otherwise. */
	private static final Map<String, String> CALLED = Map.ofEntries(Map.entry("dog", "wolf"), Map.entry("puppy", "wolf"), Map.entry("kitten", "cat"),
			Map.entry("kitty", "cat"), Map.entry("wolves", "wolf"), Map.entry("puppies", "wolf"), Map.entry("kitties", "cat"), Map.entry("pony", "horse"),
			Map.entry("ponies", "horse"), Map.entry("calves", "cow"), Map.entry("bunny", "rabbit"), Map.entry("bunnies", "rabbit"), Map.entry("foxes", "fox"));

	/** The names to look up for what a player calls an animal, the likeliest first ({@code dogs}: minecraft:dog is none, so minecraft:wolf). */
	public static List<String> names(String what) {
		String name = what.trim().toLowerCase(Locale.ROOT).replace(' ', '_');
		if (name.startsWith("minecraft:")) name = name.substring("minecraft:".length());
		List<String> names = new ArrayList<>();
		String single = name.endsWith("s") ? name.substring(0, name.length() - 1) : name;
		for (String one : List.of(name, single)) {
			String id = "minecraft:" + CALLED.getOrDefault(one, one);
			if (!names.contains(id)) names.add(id);
		}
		return names;
	}

	/** What tames each animal in the hand; the ridden ones are tamed by sitting on them until they stop throwing the rider off. */
	static final Map<String, String> TAMED_WITH = Map.of("minecraft:wolf", "bones", "minecraft:cat", "raw cod or raw salmon",
			"minecraft:parrot", "wheat, melon, pumpkin, beetroot or torchflower seeds");
	static final Set<String> BROKEN_IN = Set.of("minecraft:horse", "minecraft:donkey", "minecraft:mule", "minecraft:llama", "minecraft:trader_llama");
	/** What a saddle and the movement keys steer. */
	static final Set<String> STEERED = Set.of("minecraft:horse", "minecraft:donkey", "minecraft:mule", "minecraft:camel");
	/** The pets that sit and stand up when told. */
	static final Set<String> SITTING = TAMED_WITH.keySet();

	/** Whether the job can be done with this kind of animal; lead asks the game itself. */
	public static boolean knows(Job job, String type) {
		return switch (job) {
			case TAME -> TAMED_WITH.containsKey(type) || BROKEN_IN.contains(type);
			case RIDE -> STEERED.contains(type);
			case STAY, FOLLOW -> SITTING.contains(type);
			case LEAD -> true;
			case FISH -> false;
		};
	}

	/** What a cell is to a walking animal; BUILT is solid too, but made by somebody (planks, glass, a door). */
	enum Ground { OPEN, SOLID, BUILT, FENCE, UNKNOWN }

	/** An animal that got this far along seen open ground is in no pen; a bigger enclosure is a field, not a pen. */
	static final int PEN_REACH = 14;
	private static final int PEN_CELLS = 700;
	/** This much fence round ground not wholly seen still makes a pen. */
	private static final int PEN_FENCE = 4;
	private static final int ROOF_REACH = 6;

	/**
	 * Whether fences, gates or built walls close the ground round {@code start} in. Ground out of sight may close it too, so a few
	 * fence posts with no seen way out count as a pen: it is better to ask than to take somebody's animal.
	 */
	static boolean penned(BlockPos start, Function<BlockPos, Ground> ground) {
		PriorityQueue<BlockPos> open = new PriorityQueue<>(Comparator.comparingInt((BlockPos at) -> -far(start, at)));
		Set<BlockPos> been = new HashSet<>();
		Set<BlockPos> fence = new HashSet<>();
		boolean unseen = false;
		open.add(start.immutable());
		been.add(start.immutable());
		while (!open.isEmpty()) {
			BlockPos at = open.poll();
			if (far(start, at) >= PEN_REACH || been.size() > PEN_CELLS) return false;
			for (BlockPos beside : List.of(at.north(), at.south(), at.east(), at.west())) {
				BlockPos next = step(beside, ground, fence);
				if (next == null) {
					unseen |= ground.apply(beside) == Ground.UNKNOWN;
					continue;
				}
				if (been.add(next)) open.add(next);
			}
		}
		return !fence.isEmpty() && (!unseen || fence.size() >= PEN_FENCE);
	}

	/** Whether the first thing seen over the animal's head was built: a barn or a stable may stand open and is still somebody's. */
	static boolean roofed(BlockPos start, Function<BlockPos, Ground> ground) {
		for (int up = 1; up <= ROOF_REACH; up++) {
			Ground over = ground.apply(start.above(up));
			if (over != Ground.OPEN) return over == Ground.BUILT;
		}
		return false;
	}

	/** Where an animal walking onto this column stands: a step up, level, or down a drop; null behind a fence, a wall of blocks or the edge of sight. */
	private static BlockPos step(BlockPos beside, Function<BlockPos, Ground> ground, Set<BlockPos> fence) {
		Ground here = ground.apply(beside);
		if (here == Ground.FENCE) {
			fence.add(beside);
			return null;
		}
		if (here == Ground.UNKNOWN) return null;
		if (here == Ground.SOLID || here == Ground.BUILT) {
			BlockPos up = beside.above();
			Ground over = ground.apply(up);
			if (over == Ground.FENCE || over == Ground.BUILT) fence.add(up);
			else if (here == Ground.BUILT && over != Ground.OPEN) fence.add(beside);
			return over == Ground.OPEN ? up : null;
		}
		for (int down = 1; down <= 4; down++) {
			Ground under = ground.apply(beside.below(down));
			if (under == Ground.FENCE) {
				// The top of a fence is no floor to an animal: it stands a block and a half high.
				fence.add(beside.below(down));
				return down == 1 ? null : beside.below(down - 1);
			}
			if (under != Ground.OPEN) return beside.below(down - 1);
		}
		return beside.below(3);
	}

	private static int far(BlockPos from, BlockPos to) {
		return Math.max(Math.abs(from.getX() - to.getX()), Math.abs(from.getZ() - to.getZ()));
	}
}
