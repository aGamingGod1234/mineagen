package dev.agaminggod.mineagen.server.perception;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongPredicate;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * The one definition of "seen terrain" for every server-side judgement made on the player's behalf (fight and flee
 * steering and reachability, hazard exits, navigation): a cell is known as it is now while the eye sees it (view cone and line of
 * sight, lava opaque: {@link ObservationVisibility.Frame#seesCell}) or the body touches it (the cells the body is in
 * and, on the ground, the cells right under the foot surface). A cell perceived recently and hidden now reads as it was
 * when last perceived, never as it is now: for 10 s after it was last seen, for 30 s after the body last stood on or
 * in it. Anything else is unknown. The memory belongs to one body in one dimension: a new body (respawn) or another
 * dimension starts empty, and a body leaving the world is forgotten.
 *
 * <p>Cost: {@link #of} hands every consumer in a tick the same {@link Reader} for that eye pose, so a cell is classified
 * and ray-tested at most once per tick and pose. A cell whose remembered value equals its current value is answered
 * without a sight ray (seen or hidden, the answer is that value); once a second (on one tick of the second per
 * observer) such a cell is checked again so its last-seen tick follows actual sightings. Cells not seen from an unchanged pose stay unknown without a new ray for up
 * to a second. Expired cells are dropped once a second.
 */
public final class SeenTerrain {
	/** How long a seen cell is remembered once out of sight (10 s). */
	public static final long MEMORY_TICKS = 200L;
	/**
	 * How long a cell the body stood on or in is remembered after leaving it (30 s). The body bore its weight, so it is
	 * surer than a glance, and stepping back along the way just walked (a fight's backstep, a retreat) is the commonest
	 * use: a melee exchange easily outlasts 10 s. It still reads as it was, so a change made out of sight stays unseen.
	 */
	public static final long WALKED_MEMORY_TICKS = 600L;
	/** A pose held this long re-tests cells it could not see; a remembered cell is re-checked this often. */
	static final long RECHECK_TICKS = 20L;
	private static final Object UNKNOWN = new Object();
	// Server thread only. A value holds its body (the reader's sight source), so an entry is removed as soon as the
	// body leaves the world (respawn, dimension change, logout) and nothing keeps a departed body alive.
	private static final Map<ServerPlayer, PlayerMemory> PLAYERS = new IdentityHashMap<>();
	private static long sweptAt;
	private static boolean registered;

	private SeenTerrain() {
	}

	/** Forgets a body when it leaves its world (respawn, dimension change, logout) and everything on server stop. */
	public static synchronized void register() {
		if (registered) return;
		ServerEntityEvents.ENTITY_UNLOAD.register((entity, level) -> {
			if (entity instanceof ServerPlayer player) forget(player);
		});
		ServerLifecycleEvents.SERVER_STOPPING.register(server -> { PLAYERS.clear(); CloudDanger.clear(); });
		registered = true;
	}

	/**
	 * What this body knows of a cell right now (seen or remembered), or null when unknown, without any sight ray or
	 * memory change: for read-only audits that must not alter what the body perceives. Server thread only.
	 */
	public static BlockState remembered(ServerPlayer player, int x, int y, int z) {
		PlayerMemory state = PLAYERS.get(player);
		if (state == null || state.level != player.level()) return null;
		return state.memory.peek(BlockPos.asLong(x, y, z), player.level().getGameTime());
	}

	public static void forget(ServerPlayer player) {
		PLAYERS.remove(player);
		CloudDanger.forget(player);
	}

	/** What one read needs from the world: the current value and whether the player perceives the cell now. */
	public interface Source<V> {
		/** The cell's current value, or null when it cannot be known at all (unloaded, outside the world). */
		V live(int x, int y, int z);

		/** Whether the eye sees the cell now. Called only when the answer can change what is known. */
		boolean sees(int x, int y, int z);

		/** Action-time evidence must not reuse an earlier visibility frame after the world changes. */
		default boolean seesNow(int x, int y, int z) {
			return sees(x, y, z);
		}

		/** Whether the body touches the cell (stands in or on it): known without looking. */
		default boolean touches(int x, int y, int z) {
			return false;
		}
	}

	/** A point in one memory's history of acquired facts (see {@link Memory#changedSince}). */
	public record Stamp(Memory<?> memory, long version) {
	}

	/**
	 * Remembered cells of one observer: the value as last perceived, the tick it was last perceived and the tick it is
	 * forgotten. Also a log of the cells whose known value was acquired or changed, so a judgement built on what was
	 * known can tell whether that knowledge has moved on since.
	 */
	public static final class Memory<V> {
		private static final int INITIAL_CAP = 32;
		private static final long LIFE_MASK = 0x3FFL; // up to 1023 ticks (max lifetime is 600)
		private static final int LIFE_BITS = 10;
		private static final long MAX_TICK_DELTA = (1L << (32 - LIFE_BITS)) - 2L;

		// Flat open-addressed table: keys[i], values[i], meta[i] = ((tick - tickBase) << 10) | (until - tick).
		// Slot is occupied iff values[i] != null (values learned are always non-null).
		private long[] keys = new long[INITIAL_CAP];
		private Object[] values = new Object[INITIAL_CAP];
		private int[] meta = new int[INITIAL_CAP];
		private int mask = INITIAL_CAP - 1;
		private int size;
		private int maxFill = (INITIAL_CAP * 3) >>> 2;
		private long tickBase = Long.MIN_VALUE;

		// Ring buffer for recent changes (compact: avoids array-shift copies on prune).
		private long[] changeKeys = new long[32];
		private int[] changeTickDeltas = new int[32];
		private int changeHead;
		private int changeSize;
		private long changesBase;
		private boolean pruned;
		private long prunedAt;
		// The tick of each second on which this observer re-checks unchanged cells: one sight frame a second, not one
		// a tick, and observers spread over the second.
		private final int recheckPhase = Math.floorMod(System.identityHashCode(this), (int) RECHECK_TICKS);

		public int size() {
			return size;
		}

		/** Facts acquired so far: compare with {@link #changedSince}. */
		public Stamp stamp() {
			return new Stamp(this, changesBase + changeSize);
		}

		/**
		 * Whether a cell whose fact was acquired or changed after {@code stamp} passes {@code differs} (a cell the caller
		 * read, now known otherwise). A stamp from another memory, or older than the log keeps, counts as changed.
		 */
		public boolean changedSince(Stamp stamp, LongPredicate differs) {
			if (stamp.memory() != this || stamp.version() < changesBase) return true;
			int start = (int) (stamp.version() - changesBase);
			int len = changeKeys.length;
			int maskRing = len - 1;
			for (int index = start; index < changeSize; index++) {
				if (differs.test(changeKeys[(changeHead + index) & maskRing])) return true;
			}
			return false;
		}

		private static int hash(long key) {
			long h = key ^ (key >>> 32);
			h ^= h >>> 16;
			return (int) (h * 0x9E3779B9L);
		}

		private long entryTick(int m) {
			return tickBase + ((m >>> LIFE_BITS) & 0x3FFFFFL);
		}

		private long entryUntil(int m) {
			return tickBase + ((m >>> LIFE_BITS) & 0x3FFFFFL) + (m & LIFE_MASK);
		}

		private boolean expired(int m, long tick) {
			long t = entryTick(m);
			return tick < t || tick > t + (m & LIFE_MASK);
		}

		private int findSlot(long key) {
			int pos = hash(key) & mask;
			while (true) {
				Object v = values[pos];
				if (v == null) return -(pos + 1);
				if (keys[pos] == key) return pos;
				pos = (pos + 1) & mask;
			}
		}

		private void removeAt(int pos) {
			size--;
			int last;
			int slot;
			long k;
			while (true) {
				last = pos;
				pos = (pos + 1) & mask;
				while (true) {
					if (values[pos] == null) {
						values[last] = null;
						return;
					}
					k = keys[pos];
					slot = hash(k) & mask;
					if (last <= pos ? (last >= slot || slot > pos) : (last >= slot && slot > pos)) break;
					pos = (pos + 1) & mask;
				}
				keys[last] = k;
				values[last] = values[pos];
				meta[last] = meta[pos];
			}
		}

		private int findFreshSlot(long key, long tick) {
			int slot = findSlot(key);
			if (slot < 0) return -1;
			if (expired(meta[slot], tick)) {
				removeAt(slot);
				return -1;
			}
			return slot;
		}

		/** The remembered value without touching the memory (expired entries stay until the next prune). */
		@SuppressWarnings("unchecked")
		V peek(long key, long tick) {
			int slot = findSlot(key);
			if (slot < 0 || expired(meta[slot], tick)) return null;
			return (V) values[slot];
		}

		@SuppressWarnings("unchecked")
		V freshValue(long key, long tick) {
			int slot = findFreshSlot(key, tick);
			return slot < 0 ? null : (V) values[slot];
		}

		long freshTick(long key, long tick) {
			int slot = findFreshSlot(key, tick);
			return slot < 0 ? Long.MIN_VALUE : entryTick(meta[slot]);
		}

		long freshUntil(long key, long tick) {
			int slot = findFreshSlot(key, tick);
			return slot < 0 ? Long.MIN_VALUE : entryUntil(meta[slot]);
		}

		long[] rememberedKeys() {
			long[] out = new long[size];
			int n = 0;
			for (int i = 0; i < values.length; i++) {
				if (values[i] != null) out[n++] = keys[i];
			}
			return out;
		}

		private void ensureTickBase(long tick) {
			if (tickBase == Long.MIN_VALUE) {
				tickBase = tick;
				return;
			}
			long delta = tick - tickBase;
			if (delta >= 0L && delta <= MAX_TICK_DELTA) return;
			// Rebase all live entries and change ticks; happens only on extreme time jumps or >200k ticks (~3 hours).
			long newBase = tick;
			for (int i = 0; i < values.length; i++) {
				if (values[i] != null) {
					long t = entryTick(meta[i]);
					if (t < newBase) newBase = t;
				}
			}
			int ringMask = changeKeys.length - 1;
			for (int i = 0; i < changeSize; i++) {
				long t = tickBase + changeTickDeltas[(changeHead + i) & ringMask];
				if (t < newBase) newBase = t;
			}
			if (tick - newBase > MAX_TICK_DELTA) {
				// Time jumped so far that all older entries are expired anyway.
				Arrays.fill(values, null);
				size = 0;
				changesBase += changeSize;
				changeHead = 0;
				changeSize = 0;
				tickBase = tick;
				return;
			}
			long shift = tickBase - newBase;
			for (int i = 0; i < values.length; i++) {
				if (values[i] != null) {
					int m = meta[i];
					long newDelta = ((m >>> LIFE_BITS) & 0x3FFFFFL) + shift;
					meta[i] = ((int) newDelta << LIFE_BITS) | (m & (int) LIFE_MASK);
				}
			}
			for (int i = 0; i < changeSize; i++) {
				int idx = (changeHead + i) & ringMask;
				changeTickDeltas[idx] = (int) (changeTickDeltas[idx] + shift);
			}
			tickBase = newBase;
		}

		void learn(long key, V value, long tick, long lifetime) {
			ensureTickBase(tick);
			int slot = findSlot(key);
			boolean same = false;
			long until = tick + lifetime;
			if (slot >= 0) {
				int oldMeta = meta[slot];
				if (!expired(oldMeta, tick)) {
					same = values[slot].equals(value);
					if (same) until = Math.max(entryUntil(oldMeta), until);
				}
				long span = Math.min(LIFE_MASK, Math.max(0L, until - tick));
				values[slot] = value;
				meta[slot] = ((int) (tick - tickBase) << LIFE_BITS) | (int) span;
			} else {
				int pos = -slot - 1;
				keys[pos] = key;
				values[pos] = value;
				long span = Math.min(LIFE_MASK, Math.max(0L, until - tick));
				meta[pos] = ((int) (tick - tickBase) << LIFE_BITS) | (int) span;
				if (++size >= maxFill) rehash();
			}
			if (same) return;
			appendChange(key, (int) (tick - tickBase));
		}

		private void appendChange(long key, int tickDelta) {
			if (changeSize == changeKeys.length) {
				int oldLen = changeKeys.length;
				int newLen = oldLen << 1;
				long[] nk = new long[newLen];
				int[] nt = new int[newLen];
				int tail = oldLen - changeHead;
				System.arraycopy(changeKeys, changeHead, nk, 0, tail);
				System.arraycopy(changeKeys, 0, nk, tail, changeHead);
				System.arraycopy(changeTickDeltas, changeHead, nt, 0, tail);
				System.arraycopy(changeTickDeltas, 0, nt, tail, changeHead);
				changeKeys = nk;
				changeTickDeltas = nt;
				changeHead = 0;
			}
			int idx = (changeHead + changeSize) & (changeKeys.length - 1);
			changeKeys[idx] = key;
			changeTickDeltas[idx] = tickDelta;
			changeSize++;
		}

		private void rehash() {
			int newCap = keys.length << 1;
			int newMask = newCap - 1;
			long[] nk = new long[newCap];
			Object[] nv = new Object[newCap];
			int[] nm = new int[newCap];
			for (int i = 0; i < values.length; i++) {
				Object v = values[i];
				if (v == null) continue;
				long k = keys[i];
				int pos = hash(k) & newMask;
				while (nv[pos] != null) pos = (pos + 1) & newMask;
				nk[pos] = k;
				nv[pos] = v;
				nm[pos] = meta[i];
			}
			keys = nk;
			values = nv;
			meta = nm;
			mask = newMask;
			maxFill = (newCap * 3) >>> 2;
		}

		void prune(long tick) {
			if (pruned && tick >= prunedAt && tick - prunedAt < RECHECK_TICKS) return;
			pruned = true;
			prunedAt = tick;
			if (size > 0) {
				for (int i = 0; i < values.length; ) {
					if (values[i] != null && expired(meta[i], tick)) {
						removeAt(i);
					} else {
						i++;
					}
				}
			}
			if (changeSize > 0) {
				int ringMask = changeKeys.length - 1;
				int old = 0;
				while (old < changeSize) {
					long ct = tickBase + changeTickDeltas[(changeHead + old) & ringMask];
					if (tick - ct > WALKED_MEMORY_TICKS || tick < ct) old++;
					else break;
				}
				if (old > 0) {
					changeHead = (changeHead + old) & ringMask;
					changeSize -= old;
					changesBase += old;
				}
			}
		}
	}

	/**
	 * Reads cells as one observer knows them at one tick: {@link #known} gives the value or null when unknown. Values
	 * read are cached, so every consumer this tick agrees and pays once.
	 */
	public static final class Reader<V> {
		private final Memory<V> memory;
		private final Source<V> source;
		private final long tick;
		private LongOpenHashSet hidden;
		private Long2ObjectOpenHashMap<Object> read;
		private LongOpenHashSet eyeSeen;

		/** {@code hidden}: cells this pose already failed to see (shared while the pose holds), or a new set. */
		public Reader(Memory<V> memory, Source<V> source, long tick, LongOpenHashSet hidden) {
			this.memory = Objects.requireNonNull(memory, "memory must not be null");
			this.source = Objects.requireNonNull(source, "source must not be null");
			this.tick = tick;
			this.hidden = hidden;
			memory.prune(tick);
		}

		public long tick() {
			return tick;
		}

		/**
		 * Acquires the cells along a requested inspection ray, including its target. Each cell still passes the shared
		 * sight/contact gate; traversing a line never grants knowledge of hidden cells. Action time only.
		 */
		public void acquireSightline(Vec3 eye, Vec3 target) {
			net.minecraft.world.level.BlockGetter.traverseBlocks(eye, target, this, (reader, cell) -> {
				reader.known(cell.getX(), cell.getY(), cell.getZ());
				return null;
			}, reader -> null);
		}

		/** The facts known so far, for {@link #changedSince}. */
		public Stamp stamp() {
			return memory.stamp();
		}

		/** {@link Memory#changedSince} on this observer's memory (true when the memory was reset since). */
		public boolean changedSince(Stamp stamp, LongPredicate differs) {
			return memory.changedSince(stamp, differs);
		}

		@SuppressWarnings("unchecked")
		public V known(int x, int y, int z) {
			long key = BlockPos.asLong(x, y, z);
			if (read != null) {
				Object cached = read.get(key);
				if (cached != null) return cached == UNKNOWN ? null : (V) cached;
			} else {
				read = new Long2ObjectOpenHashMap<>(32);
			}
			V value = resolve(key, x, y, z);
			read.put(key, value == null ? UNKNOWN : value);
			return value;
		}

		/**
		 * Whether a fact about the cell is remembered now, without reading the world or casting a ray. A caller that
		 * only needs "is it known as X" can skip {@link #known} for a cell that is neither remembered nor X now.
		 */
		public boolean remembers(int x, int y, int z) {
			return memory.freshValue(BlockPos.asLong(x, y, z), tick) != null;
		}

		/** Remembered positions and values only, with no world read or sight ray, for recalling distant landings. */
		public long[] rememberedPositions() {
			return memory.rememberedKeys();
		}

		public V recalled(int x, int y, int z) {
			return memory.freshValue(BlockPos.asLong(x, y, z), tick);
		}

		public int recalledAge(int x, int y, int z) {
			long t = memory.freshTick(BlockPos.asLong(x, y, z), tick);
			return t == Long.MIN_VALUE ? 0 : (int) Math.max(0L, (tick - t + 19L) / 20L);
		}

		public boolean touches(int x, int y, int z) {
			return source.touches(x, y, z);
		}

		@SuppressWarnings("unchecked")
		private V resolve(long key, int x, int y, int z) {
			int slot = memory.findFreshSlot(key, tick);
			V rememberedValue = slot < 0 ? null : (V) memory.values[slot];
			long rememberedTick = slot < 0 ? Long.MIN_VALUE : memory.entryTick(memory.meta[slot]);
			V live = source.live(x, y, z);
			if (live == null) return rememberedValue;
			if (rememberedValue != null && rememberedValue.equals(live)) {
				// Seen or hidden, the answer is the same value: no ray, except a once-a-second check that keeps the
				// last-seen tick on the last actual sighting.
				if (tick - rememberedTick >= RECHECK_TICKS && Math.floorMod(tick, RECHECK_TICKS) == memory.recheckPhase) {
					perceive(key, x, y, z, live);
				}
				return live;
			}
			return perceive(key, x, y, z, live) ? live : rememberedValue;
		}

		/** Touch or sight now: remembers the live value from this tick. */
		private boolean perceive(long key, int x, int y, int z, V live) {
			if (source.touches(x, y, z)) {
				memory.learn(key, live, tick, WALKED_MEMORY_TICKS);
			} else if (eye(key, x, y, z)) {
				memory.learn(key, live, tick, MEMORY_TICKS);
			} else {
				return false;
			}
			return true;
		}

		private boolean eye(long key, int x, int y, int z) {
			if (eyeSeen != null && eyeSeen.contains(key)) return true;
			if (hidden != null && hidden.contains(key)) return false;
			if (source.sees(x, y, z)) {
				if (eyeSeen == null) eyeSeen = new LongOpenHashSet(16);
				eyeSeen.add(key);
				return true;
			}
			if (hidden == null) hidden = new LongOpenHashSet(16);
			hidden.add(key);
			return false;
		}

		public boolean seesNow(int x, int y, int z) {
			long key = BlockPos.asLong(x, y, z);
			refreshEye(key, x, y, z);
			V live = source.live(x, y, z);
			if (live == null || !perceive(key, x, y, z, live)) return false;
			if (read == null) read = new Long2ObjectOpenHashMap<>(16);
			read.put(key, live);
			return true;
		}

		/**
		 * Whether the eye itself sees the cell now (body contact excluded): for wording that says "seen". Remembers the
		 * cell when it does.
		 */
		public boolean eyeSeesNow(int x, int y, int z) {
			long key = BlockPos.asLong(x, y, z);
			refreshEye(key, x, y, z);
			V live = source.live(x, y, z);
			if (live == null || !eye(key, x, y, z)) return false;
			memory.learn(key, live, tick, MEMORY_TICKS);
			if (read == null) read = new Long2ObjectOpenHashMap<>(16);
			read.put(key, live);
			return true;
		}

		/** Current sight replaces both positive and negative cached evidence, even at an unchanged pose/tick. */
		private void refreshEye(long key, int x, int y, int z) {
			if (source.seesNow(x, y, z)) {
				if (hidden != null) hidden.remove(key);
				if (eyeSeen == null) eyeSeen = new LongOpenHashSet(16);
				eyeSeen.add(key);
			} else {
				if (eyeSeen != null) eyeSeen.remove(key);
				if (hidden == null) hidden = new LongOpenHashSet(16);
				hidden.add(key);
			}
		}

		/** Last tick this acquired fact remains known, without reading the world or casting a sight ray. */
		public long rememberedUntil(int x, int y, int z) {
			return memory.freshUntil(BlockPos.asLong(x, y, z), tick);
		}

		/** 0 for a cell seen now or unknown; otherwise whole seconds (at least 1) since the remembered cell was perceived. */
		public int secondsSinceSeen(int x, int y, int z) {
			if (seesNow(x, y, z)) return 0;
			long t = memory.freshTick(BlockPos.asLong(x, y, z), tick);
			return t == Long.MIN_VALUE ? 0 : (int) Math.max(1L, (tick - t + 19L) / 20L);
		}
	}

	record Contact(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
		private static final double EDGE = 1.0E-4D;

		static Contact of(AABB box, boolean onGround) {
			// Under the foot surface, not a whole cell below it: on a bottom slab (feet at y + 0.5) that is the slab.
			int minY = onGround ? Mth.floor(box.minY - EDGE) : Mth.floor(box.minY + EDGE);
			return new Contact(Mth.floor(box.minX + EDGE), minY, Mth.floor(box.minZ + EDGE),
					Mth.floor(box.maxX - EDGE), Mth.floor(box.maxY - EDGE), Mth.floor(box.maxZ - EDGE));
		}

		boolean contains(int x, int y, int z) {
			return x >= minX && x <= maxX && y >= minY && y <= maxY && z >= minZ && z <= maxZ;
		}
	}

	private static final class PlayerMemory {
		final ServerLevel level;
		final Memory<BlockState> memory = new Memory<>();
		Reader<BlockState> reader;
		Vec3 eye;
		float yaw;
		float pitch;
		long poseSince;
		LongOpenHashSet hidden;
		Contact felt;
		long feltAt;

		PlayerMemory(ServerLevel level) {
			this.level = level;
		}
	}

	private static PlayerMemory state(ServerPlayer player, ServerLevel level, long tick) {
		if (tick - sweptAt >= RECHECK_TICKS || tick < sweptAt) {
			sweptAt = tick;
			// Backstop for a removal no event reported: never keep a body that left the world. A body that has stopped
			// acting is pruned here too, so its expired cells go even though nothing reads them.
			PLAYERS.keySet().removeIf(body -> body != player && body.isRemoved());
			for (PlayerMemory remembered : PLAYERS.values()) remembered.memory.prune(tick);
		}
		PlayerMemory state = PLAYERS.get(player);
		if (state == null || state.level != level) {
			state = new PlayerMemory(level);
			PLAYERS.put(player, state);
		}
		return state;
	}

	/**
	 * Remembers the cells the body touches now, so the ground it walked stays known behind it. Cheap when the body has
	 * not moved to new cells: one comparison, and a refresh once a second. Server thread only.
	 */
	public static void feel(ServerPlayer player) {
		Objects.requireNonNull(player, "player must not be null");
		ServerLevel level = player.level();
		long tick = level.getGameTime();
		PlayerMemory state = state(player, level, tick);
		Contact contact = Contact.of(player.getBoundingBox(), player.onGround());
		if (contact.equals(state.felt) && tick >= state.feltAt && tick - state.feltAt < RECHECK_TICKS) return;
		state.felt = contact;
		state.feltAt = tick;
		state.memory.prune(tick);
		BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
		for (int x = contact.minX(); x <= contact.maxX(); x++) {
			for (int z = contact.minZ(); z <= contact.maxZ(); z++) {
				if (!level.hasChunk(x >> 4, z >> 4)) continue;
				for (int y = contact.minY(); y <= contact.maxY(); y++) {
					if (level.isOutsideBuildHeight(y)) continue;
					state.memory.learn(BlockPos.asLong(x, y, z), level.getBlockState(cursor.set(x, y, z)), tick, WALKED_MEMORY_TICKS);
				}
			}
		}
	}

	/**
	 * This player's terrain knowledge for the current tick: the same reader for every consumer while the world, tick
	 * and eye pose hold. Server thread only.
	 */
	public static Reader<BlockState> of(ServerPlayer player) {
		Objects.requireNonNull(player, "player must not be null");
		ServerLevel level = player.level();
		long tick = level.getGameTime();
		PlayerMemory state = state(player, level, tick);
		Vec3 eye = player.getEyePosition();
		float yaw = player.getYRot();
		float pitch = player.getXRot();
		boolean samePose = eye.equals(state.eye) && yaw == state.yaw && pitch == state.pitch;
		if (samePose && state.reader != null && state.reader.tick() == tick) return state.reader;
		feel(player);
		if (!samePose || state.hidden == null || tick - state.poseSince >= RECHECK_TICKS || tick < state.poseSince) {
			state.hidden = new LongOpenHashSet(16);
			state.poseSince = tick;
		}
		state.eye = eye;
		state.yaw = yaw;
		state.pitch = pitch;
		state.reader = new Reader<>(state.memory, source(player, level), tick, state.hidden);
		return state.reader;
	}

	private static Source<BlockState> source(ServerPlayer player, ServerLevel level) {
		BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
		Contact contact = Contact.of(player.getBoundingBox(), player.onGround());
		return new Source<>() {
			// Built on the first sight ray: most ticks answer every read from memory.
			private ObservationVisibility.Frame sight;
			private long sightMutations = -1L;
			private double sightEyeX = Double.NaN, sightEyeY, sightEyeZ, sightY;
			private float sightYaw, sightPitch;
			private boolean sightDescending;
			private net.minecraft.world.item.Item sightHeldItem;

			private long mutationsNow() {
				return level instanceof dev.agaminggod.mineagen.world.WorldMutationRevisionAccess access
						? access.mineagen$totalMutations() : -1L;
			}

			private ObservationVisibility.Frame captureSight(long mutations) {
				Vec3 eye = player.getEyePosition();
				sightMutations = mutations;
				sightEyeX = eye.x;
				sightEyeY = eye.y;
				sightEyeZ = eye.z;
				sightY = player.getY();
				sightYaw = player.getYRot();
				sightPitch = player.getXRot();
				sightDescending = player.isDescending();
				sightHeldItem = player.getMainHandItem().getItem();
				return ObservationVisibility.frame(level, player);
			}

			private boolean sightCurrent(long mutations) {
				if (sight == null || mutations < 0L || mutations != sightMutations) return false;
				Vec3 eye = player.getEyePosition();
				return eye.x == sightEyeX && eye.y == sightEyeY && eye.z == sightEyeZ
						&& player.getY() == sightY
						&& player.getYRot() == sightYaw && player.getXRot() == sightPitch
						&& player.isDescending() == sightDescending
						&& player.getMainHandItem().getItem() == sightHeldItem;
			}

			@Override
			public BlockState live(int x, int y, int z) {
				if (level.isOutsideBuildHeight(y) || !level.hasChunk(x >> 4, z >> 4)) return null;
				return level.getBlockState(cursor.set(x, y, z));
			}

			@Override
			public boolean sees(int x, int y, int z) {
				if (sight == null) sight = captureSight(mutationsNow());
				return sight.seesCell(cursor.set(x, y, z));
			}

			@Override
			public boolean seesNow(int x, int y, int z) {
				long mutations = mutationsNow();
				if (!sightCurrent(mutations)) sight = captureSight(mutations);
				return sight.seesCell(cursor.set(x, y, z));
			}

			@Override
			public boolean touches(int x, int y, int z) {
				return contact.contains(x, y, z);
			}
		};
	}
}
