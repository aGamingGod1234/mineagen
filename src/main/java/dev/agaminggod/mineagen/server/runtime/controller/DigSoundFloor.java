package dev.agaminggod.mineagen.server.runtime.controller;

import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

/**
 * What a dig may not take for the floor of its next step though the body could stand on it: a hanging spike, which falls
 * when the dig takes the block it hangs from, and blocks that hurt. They are waited out or dug away, and the hole is judged anew.
 */
final class DigSoundFloor {
	/** Ticks a spike that lost its hold needs to let go: vanilla's 2 and a margin. */
	static final int LET_GO_TICKS = 5;
	/** Ticks a falling spike is waited for before the drop under it is judged. */
	static final int FALL_TICKS = 40;
	private static final int LONGEST_SPIKE = 16;
	/** Sulfur spikes (26.2 and later) hang and fall like dripstone; named, since 26.1 has no such block. */
	private static final Set<String> SPIKES = Set.of("minecraft:pointed_dripstone", "minecraft:sulfur_spike");
	private static final Set<String> HURTS = Set.of("minecraft:magma_block", "minecraft:campfire", "minecraft:soul_campfire", "minecraft:cactus");

	private DigSoundFloor() {
	}

	/** Off unless -Dmineagen.dig.soundFloor=true. */
	static boolean enabled() {
		return dev.agaminggod.mineagen.server.Switches.get("dig.soundFloor");
	}

	/** Whether a body at this height stands on a floor one or two sixteenths lower than a block: mud, soul sand, a path, farmland. */
	static boolean sunken(double y) {
		double over = y - Math.floor(y);
		return over > 0.86D && over < 0.95D;
	}

	static boolean unsound(BlockState state) {
		return spike(state) || HURTS.contains(id(state));
	}

	/** A spike can fall under the body; the other unsound floors only hurt while it stands on them. */
	static boolean spike(BlockState state) {
		return SPIKES.contains(id(state));
	}

	/** A spike that grows up from ground that holds it: safe to step onto from the side or from below, not to drop onto. */
	static boolean growsUp(LevelReader level, BlockPos at, BlockState state) {
		return spike(state) && state.getOptionalValue(BlockStateProperties.VERTICAL_DIRECTION).filter(Direction.UP::equals).isPresent() && state.canSurvive(level, at);
	}

	/** Whether a spike's hold is gone, its own or that of a piece above it: it still stands, and the next ticks take it down. */
	static boolean lettingGo(LevelReader level, BlockPos at) {
		BlockPos piece = at;
		for (int up = 0; up < LONGEST_SPIKE; up++, piece = piece.above()) {
			BlockState state = level.getBlockState(piece);
			if (!SPIKES.contains(id(state))) return false;
			if (!state.canSurvive(level, piece)) return true;
		}
		return false;
	}

	private static String id(BlockState state) {
		return BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
	}
}
