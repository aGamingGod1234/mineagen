package dev.agaminggod.mineagen.server.runtime.controller;

import static dev.agaminggod.mineagen.verification.Verify.check;

import java.util.Arrays;
import java.util.List;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** Which block over the head of a pillar goes and which stays, and what is seen in the opening (build.pillarThrough). */
public final class PillarThroughVerification {
	private PillarThroughVerification() {
	}

	public static int verify() {
		int assertions = 0;
		List<BlockState> rock = beside(Blocks.STONE, Blocks.STONE, Blocks.STONE, Blocks.STONE), unseen = Arrays.asList(null, null, null, null);
		check(PillarThrough.keeps(state(Blocks.OAK_LEAVES), state(Blocks.AIR), unseen, false, 6) == null, "leaves go"); assertions++;
		check(PillarThrough.keeps(state(Blocks.STONE), null, unseen, false, 8) == null, "rock goes with nothing seen round it"); assertions++;
		check(PillarThrough.keeps(state(Blocks.STONE), null, unseen, false, 150) != null, "rock stays without a pickaxe"); assertions++;
		for (Block kept : List.of(Blocks.BEDROCK, Blocks.OAK_DOOR, Blocks.OAK_TRAPDOOR, Blocks.CHEST, Blocks.OBSIDIAN)) {
			check(PillarThrough.keeps(state(kept), state(Blocks.AIR), rock, false, 5) != null, kept + " stays"); assertions++;
		}
		check(PillarThrough.keeps(state(Blocks.STONE), state(Blocks.WATER), rock, false, 8) != null, "a block under water stays"); assertions++;
		check(PillarThrough.keeps(state(Blocks.STONE), state(Blocks.STONE), beside(Blocks.STONE, Blocks.LAVA, null, null), false, 8) != null, "a block beside lava stays"); assertions++;
		check(PillarThrough.keeps(state(Blocks.STONE), state(Blocks.GRAVEL), rock, false, 8) != null, "a block that holds up gravel stays"); assertions++;
		check(PillarThrough.keeps(state(Blocks.GRAVEL), null, rock, false, 5) != null, "gravel with more gravel possible stays"); assertions++;
		check(PillarThrough.keeps(state(Blocks.GRAVEL), state(Blocks.STONE), rock, false, 5) == null, "one gravel under rock goes"); assertions++;

		check(PillarThrough.keeps(state(Blocks.GLASS), state(Blocks.AIR), unseen, true, 5) != null, "a roof somebody built stays"); assertions++;

		// Up through solid rock: standing, jumping and just landed, before the step counts as done.
		check(!PillarThrough.midStep(0, true), "the block over the head is opened before the jump"); assertions++;
		check(PillarThrough.midStep(1, false) && PillarThrough.midStep(1, true), "the next block of rock ends neither the jump nor the landing"); assertions++;

		check(!PillarThrough.flows(state(Blocks.AIR), state(Blocks.STONE), rock), "a dry opening"); assertions++;
		check(PillarThrough.flows(state(Blocks.LAVA), null, unseen), "lava in the opening"); assertions++;
		check(PillarThrough.flows(state(Blocks.AIR), null, beside(null, null, Blocks.WATER, null)), "water beside the opening"); assertions++;
		check(PillarThrough.seenAll(state(Blocks.STONE), rock) && !PillarThrough.seenAll(null, rock) && !PillarThrough.seenAll(state(Blocks.STONE), unseen), "all sides seen or not"); assertions++;

		check(!PillarThrough.offMiddle(0.1D, -0.15D) && PillarThrough.offMiddle(0.0D, -0.21D) && PillarThrough.offMiddle(0.3D, 0.0D), "off the middle on either side"); assertions++;
		return assertions;
	}

	private static BlockState state(Block block) {
		return block.defaultBlockState();
	}

	private static List<BlockState> beside(Block... blocks) {
		return Arrays.stream(blocks).map(block -> block == null ? null : block.defaultBlockState()).collect(java.util.stream.Collectors.toCollection(java.util.ArrayList::new));
	}
}
