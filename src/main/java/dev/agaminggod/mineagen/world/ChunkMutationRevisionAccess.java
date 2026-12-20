package dev.agaminggod.mineagen.world;

import net.minecraft.core.BlockPos;

/**
 * A loaded chunk's block writes since generation: a count per section for stale scans, and the positions written
 * (bounded; past it every position counts as changed), so a structure is never named from a block placed later.
 */
public interface ChunkMutationRevisionAccess {
	long mineagen$sectionMutationRevision(int sectionIndex);

	boolean mineagen$changedSinceLoad(BlockPos position);
}
