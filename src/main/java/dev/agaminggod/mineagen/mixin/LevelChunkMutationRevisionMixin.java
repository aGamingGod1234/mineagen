package dev.agaminggod.mineagen.mixin;

import dev.agaminggod.mineagen.world.ChunkMutationRevisionAccess;
import dev.agaminggod.mineagen.world.WorldMutationRevisionAccess;
import java.util.Arrays;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Observe the actual write, including callers that bypass Level.setBlock. */
@Mixin(LevelChunk.class)
abstract class LevelChunkMutationRevisionMixin implements ChunkMutationRevisionAccess {
	@Unique
	private static final int MINEAGEN$MAX_CHANGED_POSITIONS = 4_096;
	@Unique
	private static final int MINEAGEN$BITSET_PROMOTE = 64;

	@Shadow @Final private Level level;
	@Unique
	private long[] mineagen$sectionRevisions;
	@Unique
	private Object[] mineagen$sectionChanged;
	@Unique
	private int mineagen$changedCount;
	@Unique
	private boolean mineagen$changesOverflowed;
	@Unique
	private boolean mineagen$postProcessing;

	@Inject(method = "setBlockState", at = @At("RETURN"))
	private void mineagen$recordBlockMutation(
			BlockPos position, BlockState state, int flags,
			CallbackInfoReturnable<BlockState> callback
	) {
		if (callback.getReturnValue() != null && !level.isClientSide()) {
			LevelChunk self = (LevelChunk) (Object) this;
			int section = self.getSectionIndex(position.getY());
			int sectionCount = self.getSections().length;
			if (section >= 0 && section < sectionCount) {
				if (mineagen$sectionRevisions == null) mineagen$sectionRevisions = new long[sectionCount];
				mineagen$sectionRevisions[section]++;
				// Generation's own fix-ups (fences joining, stairs shaping) are not changes made after the world was generated.
				if (!mineagen$postProcessing && !mineagen$changesOverflowed) {
					int local = ((position.getY() & 15) << 8) | ((position.getZ() & 15) << 4) | (position.getX() & 15);
					if (mineagen$recordSectionChange(section, sectionCount, local)) {
						if (++mineagen$changedCount > MINEAGEN$MAX_CHANGED_POSITIONS) {
							mineagen$sectionChanged = null;
							mineagen$changesOverflowed = true;
						}
					}
				}
			}
			((WorldMutationRevisionAccess) level).mineagen$recordWorldMutation(position);
		}
	}

	@Unique
	private boolean mineagen$recordSectionChange(int section, int sectionCount, int local) {
		Object[] sections = mineagen$sectionChanged;
		if (sections == null) sections = mineagen$sectionChanged = new Object[sectionCount];
		Object store = sections[section];
		if (store == null) {
			short[] list = new short[4];
			list[0] = (short) (local + 1);
			sections[section] = list;
			return true;
		}
		if (store instanceof long[] bits) {
			int word = local >>> 6;
			long mask = 1L << (local & 63);
			if ((bits[word] & mask) != 0L) return false;
			bits[word] |= mask;
			return true;
		}
		short[] list = (short[]) store;
		short encoded = (short) (local + 1);
		int count = 0;
		for (; count < list.length; count++) {
			short v = list[count];
			if (v == 0) break;
			if (v == encoded) return false;
		}
		if (count < list.length) {
			list[count] = encoded;
			return true;
		}
		if (list.length >= MINEAGEN$BITSET_PROMOTE) {
			long[] bits = new long[64];
			for (short v : list) {
				int idx = (v & 0xFFFF) - 1;
				bits[idx >>> 6] |= 1L << (idx & 63);
			}
			bits[local >>> 6] |= 1L << (local & 63);
			sections[section] = bits;
			return true;
		}
		short[] grown = Arrays.copyOf(list, list.length << 2);
		grown[count] = encoded;
		sections[section] = grown;
		return true;
	}

	@Inject(method = "postProcessGeneration", at = @At("HEAD"))
	private void mineagen$beginPostProcessing(ServerLevel level, CallbackInfo callback) {
		mineagen$postProcessing = true;
	}

	@Inject(method = "postProcessGeneration", at = @At("RETURN"))
	private void mineagen$endPostProcessing(ServerLevel level, CallbackInfo callback) {
		mineagen$postProcessing = false;
	}

	@Override
	public long mineagen$sectionMutationRevision(int sectionIndex) {
		long[] revisions = mineagen$sectionRevisions;
		return revisions == null || sectionIndex < 0 || sectionIndex >= revisions.length ? 0L : revisions[sectionIndex];
	}

	@Override
	public boolean mineagen$changedSinceLoad(BlockPos position) {
		if (mineagen$changesOverflowed) return true;
		Object[] sections = mineagen$sectionChanged;
		if (sections == null) return false;
		LevelChunk self = (LevelChunk) (Object) this;
		int section = self.getSectionIndex(position.getY());
		if (section < 0 || section >= sections.length) return false;
		Object store = sections[section];
		if (store == null) return false;
		int local = ((position.getY() & 15) << 8) | ((position.getZ() & 15) << 4) | (position.getX() & 15);
		if (store instanceof long[] bits) return (bits[local >>> 6] & (1L << (local & 63))) != 0L;
		short encoded = (short) (local + 1);
		for (short v : (short[]) store) {
			if (v == 0) return false;
			if (v == encoded) return true;
		}
		return false;
	}
}
