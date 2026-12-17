package dev.agaminggod.mineagen.world;

import java.util.Arrays;

public final class WorldMutationRevisions {
	// A 257-block sight query touches at most sixteen regions; sixteen agents fit the index.
	private static final int REGION_SHIFT = 8;
	private static final int MAXIMUM_RADIUS = 512;
	private static final int CHUNK_SHIFT = 4;
	private static final int CAPACITY = 256;
	private LruTable regions;
	private LruTable chunks;
	private long sequence;
	private volatile long totalMutations;

	public synchronized long revision(int centerX, int centerZ, int radius) {
		if (radius < 0 || radius >= MAXIMUM_RADIUS) throw new IllegalArgumentException("invalid observation radius");
		// Navigation samples a chunk plus neighboring collision reach (radius 9).
		// Keep wide perception queries coarse without invalidating local searches for distant writes.
		int shift = radius < (1 << CHUNK_SHIFT) ? CHUNK_SHIFT : REGION_SHIFT;
		LruTable index;
		if (shift == CHUNK_SHIFT) {
			index = chunks;
			if (index == null) chunks = index = new LruTable();
		} else {
			index = regions;
			if (index == null) regions = index = new LruTable();
		}
		int minimumX = (int) (((long) centerX - radius) >> shift);
		int maximumX = (int) (((long) centerX + radius) >> shift);
		int minimumZ = (int) (((long) centerZ - radius) >> shift);
		int maximumZ = (int) (((long) centerZ + radius) >> shift);
		long revision = 0L;
		for (int x = minimumX; x <= maximumX; x++) {
			for (int z = minimumZ; z <= maximumZ; z++) {
				long key = key(x, z);
				long stamp = index.getTouch(key);
				if (stamp == 0L) {
					// Recreated regions must never revive a cache key from before eviction.
					stamp = ++sequence;
					index.putNew(key, stamp);
				}
				if (stamp > revision) revision = stamp;
			}
		}
		return revision;
	}

	public synchronized void recordMutation(int blockX, int blockZ) {
		totalMutations++;
		LruTable r = regions;
		if (r != null) r.updateIfPresent(key(blockX >> REGION_SHIFT, blockZ >> REGION_SHIFT), this);
		LruTable c = chunks;
		if (c != null) c.updateIfPresent(key(blockX >> CHUNK_SHIFT, blockZ >> CHUNK_SHIFT), this);
	}

	public long totalMutations() {
		return totalMutations;
	}

	synchronized int retainedRegions() {
		return regions == null ? 0 : regions.size;
	}

	private static long key(int regionX, int regionZ) {
		return ((long) regionX << 32) | (regionZ & 0xffffffffL);
	}

	private static final class LruTable {
		private static final int NONE = 511;
		private static final int MASK9 = 511;
		private static final int BUCKET_MASK = CAPACITY - 1;
		private static final long REBASE_LIMIT = 0x7FFF_0000L;

		private long[] keys;
		private int[] stampOffsets;
		// Packs prev(0..8), next(9..17), hashNext(18..26), each 9-bit unsigned with 511 as NONE.
		private int[] links;
		private short[] buckets;
		private long stampBase;
		private long presentMask;
		private int size;
		private int head = NONE;
		private int tail = NONE;

		LruTable() {
			this.keys = new long[16];
			this.stampOffsets = new int[16];
			this.links = new int[16];
			this.buckets = new short[CAPACITY];
			Arrays.fill(this.buckets, (short) NONE);
		}

		private static int bucket(long key) {
			long h = key ^ (key >>> 32);
			h ^= (h >>> 16);
			return (int) (h * 0x9E3779B9L >>> 24) & BUCKET_MASK;
		}

		private int find(long key, int b) {
			int slot = buckets[b] & 0xFFFF;
			while (slot != NONE) {
				if (keys[slot] == key) return slot;
				slot = (links[slot] >>> 18) & MASK9;
			}
			return NONE;
		}

		long getTouch(long key) {
			int b = bucket(key);
			int slot = find(key, b);
			if (slot == NONE) return 0L;
			moveToTail(slot);
			return stampBase + Integer.toUnsignedLong(stampOffsets[slot]);
		}

		void updateIfPresent(long key, WorldMutationRevisions owner) {
			int b = bucket(key);
			if ((presentMask & (1L << (b & 63))) == 0L) return;
			int slot = find(key, b);
			if (slot == NONE) return;
			moveToTail(slot);
			setStamp(slot, ++owner.sequence);
		}

		void putNew(long key, long stamp) {
			int slot;
			if (size < CAPACITY) {
				if (size == keys.length) grow();
				slot = size++;
			} else {
				slot = evictHead();
			}
			int b = bucket(key);
			presentMask |= (1L << (b & 63));
			int prevBucketHead = buckets[b] & 0xFFFF;
			buckets[b] = (short) slot;
			keys[slot] = key;
			int oldTail = tail;
			links[slot] = (oldTail & MASK9) | (NONE << 9) | ((prevBucketHead & MASK9) << 18);
			if (oldTail != NONE) {
				links[oldTail] = (links[oldTail] & ~(MASK9 << 9)) | ((slot & MASK9) << 9);
			} else {
				head = slot;
			}
			tail = slot;
			setStamp(slot, stamp);
		}

		private void setStamp(int slot, long stamp) {
			if (stampBase == 0L) stampBase = stamp - 1L;
			long delta = stamp - stampBase;
			if (delta <= 0L || delta >= REBASE_LIMIT) {
				long minStamp = stamp;
				for (int i = 0; i < size; i++) {
					if (i == slot) continue;
					long s = stampBase + Integer.toUnsignedLong(stampOffsets[i]);
					if (s < minStamp) minStamp = s;
				}
				long nextBase = minStamp - 1L;
				long shift = stampBase - nextBase;
				for (int i = 0; i < size; i++) {
					if (i == slot) continue;
					stampOffsets[i] = (int) (Integer.toUnsignedLong(stampOffsets[i]) + shift);
				}
				stampBase = nextBase;
				delta = stamp - stampBase;
			}
			stampOffsets[slot] = (int) delta;
		}

		private void grow() {
			int nextCap = Math.min(CAPACITY, keys.length << 2);
			keys = Arrays.copyOf(keys, nextCap);
			stampOffsets = Arrays.copyOf(stampOffsets, nextCap);
			links = Arrays.copyOf(links, nextCap);
		}

		private void moveToTail(int slot) {
			if (slot == tail) return;
			int l = links[slot];
			int p = l & MASK9;
			int n = (l >>> 9) & MASK9;
			if (p != NONE) links[p] = (links[p] & ~(MASK9 << 9)) | (n << 9);
			else head = n;
			if (n != NONE) links[n] = (links[n] & ~MASK9) | p;
			int oldTail = tail;
			links[oldTail] = (links[oldTail] & ~(MASK9 << 9)) | (slot << 9);
			links[slot] = (l & (MASK9 << 18)) | oldTail | (NONE << 9);
			tail = slot;
		}

		private int evictHead() {
			int victim = head;
			int l = links[victim];
			int nextHead = (l >>> 9) & MASK9;
			head = nextHead;
			if (nextHead != NONE) links[nextHead] = (links[nextHead] & ~MASK9) | NONE;
			else tail = NONE;
			int b = bucket(keys[victim]);
			int cur = buckets[b] & 0xFFFF;
			int prevInBucket = NONE;
			while (cur != victim) {
				prevInBucket = cur;
				cur = (links[cur] >>> 18) & MASK9;
			}
			int nextInBucket = (l >>> 18) & MASK9;
			if (prevInBucket == NONE) buckets[b] = (short) nextInBucket;
			else links[prevInBucket] = (links[prevInBucket] & ~(MASK9 << 18)) | (nextInBucket << 18);
			return victim;
		}
	}
}
