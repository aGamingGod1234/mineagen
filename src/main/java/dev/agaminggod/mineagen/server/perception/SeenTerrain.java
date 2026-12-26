package dev.agaminggod.mineagen.server.perception;

import dev.agaminggod.mineagen.server.WorldMemory;
import dev.agaminggod.mineagen.world.ReadyChunks;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongPredicate;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * The one definition of "seen terrain" for server-side judgements made for the player (fight and flee steering,
 * hazard exits, navigation): a cell is known as it is now while the eye sees it ({@link ObservationVisibility.Frame#seesCell})
 * or the body touches it; a hidden cell reads as last perceived for {@link #MEMORY_TICKS} after it was seen, or
 * {@link #WALKED_MEMORY_TICKS} after it was stood on. Anything else is unknown. Memory is per body and dimension.
 * <p>{@link #of} gives every consumer in a tick the same {@link Reader}, so a cell is ray-tested at most once per tick
 * and pose; an unchanged remembered cell is re-checked only once a second.
 */
public final class SeenTerrain {
	/** 10 s. */
	public static final long MEMORY_TICKS = 200L;
	/** 30 s: the body bore its weight, and a fight's backstep or a retreat easily outlasts 10 s. Still reads as it was. */
	public static final long WALKED_MEMORY_TICKS = 600L;
	/** A pose held this long re-tests cells it could not see; a remembered cell is re-checked this often. */
	static final long RECHECK_TICKS = 20L;
	private static final Object UNKNOWN = new Object();
	// Server thread only. A value holds its body, so an entry goes as soon as the body leaves the world.
	private static final Map<ServerPlayer, PlayerMemory> PLAYERS = WorldMemory.perWorld(new IdentityHashMap<>());
	private static long sweptAt;
	private static boolean registered;

	private SeenTerrain() {
	}

	/** Forgets a body when it leaves its world (respawn, dimension change, logout). */
	public static synchronized void register() {
		if (registered) return;
		ServerEntityEvents.ENTITY_UNLOAD.register((entity, level) -> {
			if (entity instanceof ServerPlayer player) forget(player);
		});
		registered = true;
	}

	/** What this body knows of a cell now, or null, without any sight ray or memory change: for read-only audits. Server thread only. */
	public static BlockState remembered(ServerPlayer player, int x, int y, int z) {
		PlayerMemory state = PLAYERS.get(player);
		if (state == null || state.level != player.level()) return null;
		return state.memory.peek(BlockPos.asLong(x, y, z), player.level().getGameTime());
	}

	public static void forget(ServerPlayer player) {
		PLAYERS.remove(player);
		CloudDanger.forget(player);
	}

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

	/** Remembered cells of one observer (value, last perceived, forget tick), plus a log of acquired or changed facts for {@link Memory#changedSince}. */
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
		private int homeShift = Long.numberOfLeadingZeros(INITIAL_CAP - 1);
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
		// The tick of each second on which this observer re-checks unchanged cells, spreading observers over the second.
		private final int recheckPhase = Math.floorMod(System.identityHashCode(this), (int) RECHECK_TICKS);

		public int size() {
			return size;
		}

		/** Facts acquired so far: compare with {@link #changedSince}. */
		public Stamp stamp() {
			return new Stamp(this, changesBase + changeSize);
		}

		/** Whether a cell whose fact changed after {@code stamp} passes {@code differs}; a foreign or too-old stamp counts as changed. */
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

		/** The home slot: the top bits of the product, which every bit of x, y and z reaches, so neighbouring cells spread out. */
		private int home(long key) {
			return (int) ((key * 0x9E3779B97F4A7C15L) >>> homeShift);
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
			int pos = home(key);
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
					slot = home(k);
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
			homeShift = Long.numberOfLeadingZeros(newMask);
			long[] nk = new long[newCap];
			Object[] nv = new Object[newCap];
			int[] nm = new int[newCap];
			for (int i = 0; i < values.length; i++) {
				Object v = values[i];
				if (v == null) continue;
				long k = keys[i];
				int pos = home(k);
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

	/** Cells as one observer knows them at one tick; values are cached so every consumer this tick agrees and pays once. */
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

		/** The cell as it is now, seen or not: only to tell whether what is known of it is still so. */
		public V live(int x, int y, int z) {
			return source.live(x, y, z);
		}

		/** Whether an unchanged remembered cell may be looked at again this tick, which lets it be remembered for longer. */
		public boolean rechecks() {
			return Math.floorMod(tick, RECHECK_TICKS) == memory.recheckPhase;
		}

		/** Acquires the cells along an inspection ray; each still passes the sight/contact gate. Action time only. */
		public void acquireSightline(Vec3 eye, Vec3 target) {
			net.minecraft.world.level.BlockGetter.traverseBlocks(eye, target, this, (reader, cell) -> {
				reader.known(cell.getX(), cell.getY(), cell.getZ());
				return null;
			}, reader -> null);
		}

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

		/** Whether a fact about the cell is remembered now, without reading the world or casting a ray. */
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
				// Seen or hidden, the answer is the same value: no ray, except a once-a-second check of the last-seen tick.
				if (tick - rememberedTick >= RECHECK_TICKS && rechecks()) {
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

		/** Whether the eye itself sees the cell now (contact excluded), for wording that says "seen"; remembers it if so. */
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
			// Backstop for a removal no event reported, also pruning bodies that stopped acting.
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

	/** Remembers the cells the body touches now, so walked ground stays known behind it. Server thread only. */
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
				if (!ReadyChunks.ready(level, x >> 4, z >> 4)) continue;
				for (int y = contact.minY(); y <= contact.maxY(); y++) {
					if (level.isOutsideBuildHeight(y)) continue;
					state.memory.learn(BlockPos.asLong(x, y, z), level.getBlockState(cursor.set(x, y, z)), tick, WALKED_MEMORY_TICKS);
				}
			}
		}
	}

	/** This player's terrain knowledge for the current tick, one reader while the world, tick and eye pose hold. Server thread only. */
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
				return level.isOutsideBuildHeight(y) ? null : ReadyChunks.state(level, cursor.set(x, y, z));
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
