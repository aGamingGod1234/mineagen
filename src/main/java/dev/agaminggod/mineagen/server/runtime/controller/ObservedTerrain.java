package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView;
import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.Objects;
import java.util.function.LongPredicate;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Terrain as the player knows it ({@link SeenTerrain}: seen now, touched, or remembered from the last 10 s as it looked
 * then), for fight and flee. A cell nobody knows reads as unknown ({@link Cell#UNLOADED}, which every rule refuses), so
 * hidden ramps, floors and drops never shape a route or a refusal. One view keeps the value each cell first read as,
 * so a check that spans ticks judges one consistent picture. A read that puts an unknown cell beside a known open one
 * (air, water, a ladder) marks where a route could continue out of sight: a search that ran into one cannot claim the
 * target is unreachable. A view made for a check also notes the facts known when it began, so the check can tell
 * whether what the player knows of the cells it read has changed since (never whether the hidden world has).
 * Traversal follows navigation's rules ({@link MinecraftNavigationWorld}: no jump from honey or cobweb, slow ground,
 * lava beside a cell, fire a gap jump clears, magma safe for a protected body) read from the known block states; a
 * rule that needs a cell nobody knows keeps the plain default, never the hidden value.
 */
final class ObservedTerrain implements WalkabilityView {
	private static final int[][] FACES = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};
	private static final Cell[] CELL_VALUES = Cell.values();

	/** What the player knows of one cell now: its navigation class, or null when unknown. */
	@FunctionalInterface
	interface Known {
		Cell cellAt(GridPosition position);

		default Cell cellAt(int x, int y, int z) {
			return cellAt(new GridPosition(x, y, z));
		}

		/** The known block state, or null when unknown or when this source only knows classes. */
		default BlockState state(GridPosition position) {
			return null;
		}

		default BlockState state(int x, int y, int z) {
			return state(new GridPosition(x, y, z));
		}

		/** The body's Soul Speed level and Weaving, which change how fast it crosses ground. */
		default int soulSpeedLevel() {
			return 0;
		}

		default boolean weaving() {
			return false;
		}
	}

	/** The observer's acquired facts: where they stand now, and which cells got one since a stamp. */
	interface Facts {
		SeenTerrain.Stamp now();

		boolean changedSince(SeenTerrain.Stamp stamp, LongPredicate differs);
	}

	private Known known;
	private Integer movementLevel;
	private int levelBand;
	private final Long2ByteOpenHashMap read = new Long2ByteOpenHashMap(32);
	private Long2ObjectOpenHashMap<BlockState> states;
	private Long2ByteOpenHashMap jumps;
	private Long2DoubleOpenHashMap speeds;
	private Long2IntOpenHashMap exposures;
	private Long2ByteOpenHashMap flows;
	private final Facts facts;
	private SeenTerrain.Stamp stamp;
	private boolean stale;
	private ToIntFunction<GridPosition> contactCost;
	private boolean openUnknown;
	private int unknownReads;

	ObservedTerrain(Known known, Facts facts) {
		this.known = Objects.requireNonNull(known, "known must not be null");
		this.facts = facts;
		this.stamp = facts == null ? null : facts.now();
		this.read.defaultReturnValue((byte) -1);
	}

	/** This player's knowledge of the terrain from this tick's eyes and memory, for this tick's steering. */
	static ObservedTerrain of(ServerPlayer player) {
		return new ObservedTerrain(known(player), null);
	}

	/** Restrict standing destinations to this deck without changing any acquired terrain facts. */
	ObservedTerrain onLevel(int y) {
		return onLevel(y, 0);
	}

	/**
	 * As {@link #onLevel(int)}, also standing up to {@code band} blocks above or below the deck: one-block steps up and
	 * drops are planned between those levels, never gap jumps, swims or climbs.
	 */
	ObservedTerrain onLevel(int y, int band) {
		movementLevel = y;
		levelBand = Math.max(0, band);
		return this;
	}

	@Override
	public boolean isStandable(GridPosition position) {
		return isStandable(position.x(), position.y(), position.z());
	}

	private boolean isStandable(int x, int y, int z) {
		return (movementLevel == null || Math.abs(y - movementLevel) <= levelBand)
				&& isBodyClear(x, y, z) && isBodyClear(x, y + 1, z) && cellAt(x, y - 1, z) == Cell.SAFE_SUPPORT;
	}

	@Override
	public boolean canJumpGap(GridPosition from, GridPosition to) {
		return movementLevel == null && canJumpFrom(from.x(), from.y(), from.z());
	}

	@Override
	public boolean canJumpGap(int fromX, int fromY, int fromZ, int toX, int toY, int toZ) {
		return movementLevel == null && canJumpFrom(fromX, fromY, fromZ);
	}

	@Override
	public dev.agaminggod.mineagen.client.navigation.TraversalType traversalAt(GridPosition position) {
		return traversalAt(position.x(), position.y(), position.z());
	}

	@Override
	public dev.agaminggod.mineagen.client.navigation.TraversalType traversalAt(int x, int y, int z) {
		if (movementLevel != null) return isStandable(x, y, z) ? dev.agaminggod.mineagen.client.navigation.TraversalType.WALK : null;
		if (isStandable(x, y, z)) return dev.agaminggod.mineagen.client.navigation.TraversalType.WALK;
		Cell feet = cellAt(x, y, z);
		if (feet == Cell.WATER) {
			Cell above = cellAt(x, y + 1, z);
			if (above == Cell.CLEAR || above == Cell.CLIMBABLE || above == Cell.WATER) return dev.agaminggod.mineagen.client.navigation.TraversalType.SWIM;
		} else if (feet == Cell.CLIMBABLE && isBodyClear(x, y + 1, z)) {
			return dev.agaminggod.mineagen.client.navigation.TraversalType.CLIMB;
		}
		return null;
	}

	@Override
	public boolean isBodyClear(int x, int y, int z) {
		Cell cell = cellAt(x, y, z);
		return cell == Cell.CLEAR || cell == Cell.CLIMBABLE;
	}

	@Override
	public boolean isSubmerged(int x, int y, int z) {
		return cellAt(x, y, z) == Cell.WATER && cellAt(x, y + 1, z) == Cell.WATER;
	}

	@Override
	public boolean isGapClear(int x, int y, int z) {
		Cell cell = cellAt(x, y, z);
		return cell == Cell.CLEAR || cell == Cell.CLIMBABLE || cell == Cell.WATER;
	}

	@Override
	public int gapExposureCost(int x, int y, int z) {
		if (cellAt(x, y, z) == Cell.HAZARD) return 40;
		for (int depth = 1; depth <= dev.agaminggod.mineagen.client.navigation.LocalPathfinder.MAX_DROP_BLOCKS + 1; depth++) {
			Cell below = cellAt(x, y - depth, z);
			if (below == Cell.HAZARD || below == Cell.UNLOADED) return 40;
			if (below == Cell.SAFE_SUPPORT || below == Cell.WATER) return 0;
		}
		return 40;
	}

	/** As {@link #of}, also noting the facts known now so a later {@link #unchanged} can tell an answer is stale. */
	static ObservedTerrain forCheck(ServerPlayer player) {
		return new ObservedTerrain(known(player), new Facts() {
			@Override
			public SeenTerrain.Stamp now() {
				return SeenTerrain.of(player).stamp();
			}

			@Override
			public boolean changedSince(SeenTerrain.Stamp stamp, LongPredicate differs) {
				return SeenTerrain.of(player).changedSince(stamp, differs);
			}
		});
	}

	/** Extra cost from visible contact hazards, frozen by the caller for this check; terrain knowledge stays unchanged. */
	ObservedTerrain withContactCost(ToIntFunction<GridPosition> cost) {
		contactCost = cost;
		return this;
	}

	/** A view for a pure check over {@code memory}. */
	static ObservedTerrain forCheck(Known known, SeenTerrain.Memory<?> memory) {
		return new ObservedTerrain(known, new Facts() {
			@Override
			public SeenTerrain.Stamp now() {
				return memory.stamp();
			}

			@Override
			public boolean changedSince(SeenTerrain.Stamp stamp, LongPredicate differs) {
				return memory.changedSince(stamp, differs);
			}
		});
	}

	/**
	 * A view over a plain terrain model for pure checks: {@code sight} says which cells the eye sees at {@code tick};
	 * {@code memory} carries what earlier views saw (pass the same one to model a later look).
	 */
	static ObservedTerrain over(WalkabilityView world, SeenTerrain.Memory<Cell> memory, long tick, Predicate<GridPosition> sight) {
		return new ObservedTerrain(known(reader(world, memory, tick, sight)), null);
	}

	/** A reader over a plain terrain model whose eye sees {@code sight} at {@code tick}. */
	static SeenTerrain.Reader<Cell> reader(WalkabilityView world, SeenTerrain.Memory<Cell> memory, long tick, Predicate<GridPosition> sight) {
		return new SeenTerrain.Reader<>(memory, new SeenTerrain.Source<>() {
			@Override
			public Cell live(int x, int y, int z) {
				Cell cell = world.cellAt(x, y, z);
				return cell == Cell.UNLOADED ? null : cell;
			}

			@Override
			public boolean sees(int x, int y, int z) {
				return sight.test(new GridPosition(x, y, z));
			}
		}, tick, null);
	}

	/** Cells as {@code reader} knows them. */
	static Known known(SeenTerrain.Reader<Cell> reader) {
		return new Known() {
			@Override public Cell cellAt(GridPosition position) { return reader.known(position.x(), position.y(), position.z()); }
			@Override public Cell cellAt(int x, int y, int z) { return reader.known(x, y, z); }
		};
	}

	/** {@link #over(WalkabilityView, SeenTerrain.Memory, long, Predicate)} with nothing remembered. */
	static ObservedTerrain over(WalkabilityView world, Predicate<GridPosition> sight) {
		return over(world, new SeenTerrain.Memory<>(), 0L, sight);
	}

	/** Navigation classes and block states of the cells this player knows this tick, for this body. */
	static Known known(ServerPlayer player) {
		return known(SeenTerrain.of(player), player.level(), MinecraftNavigationWorld.magmaProtected(player),
				MinecraftNavigationWorld.soulSpeedLevel(player), player.hasEffect(MobEffects.WEAVING));
	}

	/** Cells as {@code seen} knows them, for a body with this magma protection, Soul Speed and Weaving. */
	static Known known(SeenTerrain.Reader<BlockState> seen, BlockGetter level, boolean magmaProtected, int soulSpeed, boolean weaving) {
		AcquiredGeometry geometry = new AcquiredGeometry(level, position -> seen.known(position.getX(), position.getY(), position.getZ()));
		BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
		return new Known() {
			@Override
			public Cell cellAt(GridPosition position) {
				return cellAt(position.x(), position.y(), position.z());
			}

			@Override
			public Cell cellAt(int x, int y, int z) {
				BlockState state = seen.known(x, y, z);
				if (state == null) return null;
				var shape = geometry.shape(state, cursor.set(x, y, z));
				if (shape == null) return null;
				boolean standingWater = state.is(Blocks.WATER) && oneBlockDeep(seen, geometry, x, y, z, cursor);
				return MinecraftNavigationWorld.classifyCell(state, shape, standingWater, magmaProtected);
			}

			@Override
			public BlockState state(GridPosition position) {
				return seen.known(position.x(), position.y(), position.z());
			}

			@Override
			public BlockState state(int x, int y, int z) {
				return seen.known(x, y, z);
			}

			@Override
			public int soulSpeedLevel() {
				return soulSpeed;
			}

			@Override
			public boolean weaving() {
				return weaving;
			}
		};
	}

	/** Water one block deep on known support with known open air above (the planner walks through it). */
	private static boolean oneBlockDeep(SeenTerrain.Reader<BlockState> seen, AcquiredGeometry geometry, int x, int y, int z,
			BlockPos.MutableBlockPos cursor) {
		BlockState above = seen.known(x, y + 1, z);
		BlockState support = seen.known(x, y - 1, z);
		if (above == null || support == null || !above.getFluidState().isEmpty()) return false;
		var aboveShape = geometry.shape(above, cursor.set(x, y + 1, z));
		var supportShape = geometry.shape(support, cursor.set(x, y - 1, z));
		if (aboveShape == null || supportShape == null || !aboveShape.isEmpty() || support.getFluidState().is(FluidTags.WATER)) return false;
		return MinecraftNavigationWorld.classifyCell(support, supportShape, false) == Cell.SAFE_SUPPORT;
	}

	/**
	 * Reads later cells through {@code now} (a check spanning ticks looks through the current tick's eyes); cells
	 * already read keep the value they read as.
	 */
	void rebind(Known now) {
		known = Objects.requireNonNull(now, "now must not be null");
	}

	/** Exact acquired states used by melee rays, including unknowns and neighbour-dependent fence shapes. */
	BlockState stateAt(GridPosition position) {
		return stateAt(position.x(), position.y(), position.z());
	}

	private BlockState stateAt(int x, int y, int z) {
		long key = BlockPos.asLong(x, y, z);
		if (states == null) states = new Long2ObjectOpenHashMap<>(32);
		if (!states.containsKey(key)) {
			BlockState s = known.state(x, y, z);
			states.put(key, s);
			return s;
		}
		return states.get(key);
	}

	@Override
	public Cell cellAt(GridPosition position) {
		return cellAt(position.x(), position.y(), position.z());
	}

	@Override
	public Cell cellAt(int x, int y, int z) {
		long key = BlockPos.asLong(x, y, z);
		byte ord = read.get(key);
		Cell cell;
		if (ord < 0) {
			Cell value = known.cellAt(x, y, z);
			cell = value == null ? Cell.UNLOADED : value;
			read.put(key, (byte) cell.ordinal());
			if (!openUnknown) openUnknown = borders(x, y, z, cell);
		} else {
			cell = CELL_VALUES[ord];
		}
		if (cell == Cell.UNLOADED) unknownReads++;
		return cell;
	}

	@Override
	public boolean canJumpFrom(GridPosition position) {
		return canJumpFrom(position.x(), position.y(), position.z());
	}

	@Override
	public boolean canJumpFrom(int x, int y, int z) {
		if (movementLevel != null && levelBand == 0) return false;
		long key = BlockPos.asLong(x, y, z);
		if (jumps == null) {
			jumps = new Long2ByteOpenHashMap(16);
			jumps.defaultReturnValue((byte) -1);
		}
		byte cached = jumps.get(key);
		if (cached >= 0) return cached != 0;
		BlockState feet = known.state(x, y, z);
		BlockState head = known.state(x, y + 1, z);
		BlockState support = known.state(x, y - 1, z);
		boolean result = feet == null || head == null || support == null || MinecraftNavigationWorld.canJump(feet, head, support);
		jumps.put(key, result ? (byte) 1 : (byte) 0);
		return result;
	}

	@Override
	public double movementSpeedMultiplier(GridPosition position) {
		return movementSpeedMultiplier(position.x(), position.y(), position.z());
	}

	@Override
	public double movementSpeedMultiplier(int x, int y, int z) {
		long key = BlockPos.asLong(x, y, z);
		if (speeds == null) {
			speeds = new Long2DoubleOpenHashMap(32);
			speeds.defaultReturnValue(Double.NaN);
		}
		double cached = speeds.get(key);
		if (!Double.isNaN(cached)) return cached;
		double value = 1.0D;
		if (cellAt(x, y, z) != Cell.UNLOADED) {
			BlockState feet = known.state(x, y, z);
			BlockState head = known.state(x, y + 1, z);
			BlockState support = known.state(x, y - 1, z);
			if (feet != null && head != null && support != null) {
				value = MinecraftNavigationWorld.movementSpeed(feet, head, support, known.soulSpeedLevel(), known.weaving());
			}
		}
		speeds.put(key, value);
		return value;
	}

	@Override
	public boolean teleportsOnContact(GridPosition position) {
		BlockState state = stateAt(position.x(), position.y(), position.z());
		return state != null && (state.is(Blocks.END_PORTAL) || state.is(Blocks.END_GATEWAY));
	}

	@Override
	public int exposureCost(GridPosition position) {
		return exposureCost(position.x(), position.y(), position.z());
	}

	@Override
	public int exposureCost(int x, int y, int z) {
		int extra = (contactCost == null || cellAt(x, y, z) == Cell.UNLOADED) ? 0
				: contactCost.applyAsInt(new GridPosition(x, y, z));
		long key = BlockPos.asLong(x, y, z);
		if (exposures == null) {
			exposures = new Long2IntOpenHashMap(32);
			exposures.defaultReturnValue(-1);
		}
		int cost = exposures.get(key);
		if (cost < 0) {
			MinecraftNavigationWorld.StateRead stateRead = known::state;
			cost = lavaFlowsInto(x, y, z) ? MinecraftNavigationWorld.LAVA_FLOW_COST
					: MinecraftNavigationWorld.lavaExposure(stateRead, x, y, z) ? MinecraftNavigationWorld.LAVA_BESIDE_COST
					: MinecraftNavigationWorld.fireBeside(stateRead, x, y, z) ? MinecraftNavigationWorld.FIRE_BESIDE_COST : 0;
			exposures.put(key, cost);
		}
		return extra + cost;
	}

	/** Seen leaves under the feet cost as {@link MinecraftNavigationWorld#surfaceCost}: walking round a tree beats crossing its crown. */
	@Override
	public int surfaceCost(GridPosition position) {
		return surfaceCost(position.x(), position.y(), position.z());
	}

	@Override
	public int surfaceCost(int x, int y, int z) {
		BlockState below = known.state(x, y - 1, z);
		return below != null && below.is(net.minecraft.tags.BlockTags.LEAVES) ? MinecraftNavigationWorld.LEAVES_COST : 0;
	}

	@Override
	public boolean lavaFlowsInto(GridPosition position) {
		return lavaFlowsInto(position.x(), position.y(), position.z());
	}

	private boolean lavaFlowsInto(int x, int y, int z) {
		long key = BlockPos.asLong(x, y, z);
		if (flows == null) {
			flows = new Long2ByteOpenHashMap(32);
			flows.defaultReturnValue((byte) -1);
		}
		byte cached = flows.get(key);
		if (cached >= 0) return cached != 0;
		boolean result = MinecraftNavigationWorld.lavaContact(known::state, x, y, z);
		flows.put(key, result ? (byte) 1 : (byte) 0);
		return result;
	}

	@Override
	public boolean lavaFillsNext(GridPosition position) {
		return MinecraftNavigationWorld.lavaFills(known::state, position.x(), position.y(), position.z());
	}

	/** True when this new read puts an unknown cell face to face with a known open one (among cells read so far). */
	private boolean borders(int x, int y, int z, Cell cell) {
		boolean unknown = cell == Cell.UNLOADED;
		if (!unknown && !open(cell)) return false;
		for (int[] face : FACES) {
			byte ord = read.get(BlockPos.asLong(x + face[0], y + face[1], z + face[2]));
			if (ord < 0) continue;
			Cell neighbour = CELL_VALUES[ord];
			if (unknown ? open(neighbour) : neighbour == Cell.UNLOADED) return true;
		}
		return false;
	}

	private static boolean open(Cell cell) {
		return cell == Cell.CLEAR || cell == Cell.WATER || cell == Cell.CLIMBABLE;
	}

	/** Whether a read so far found an unknown cell beside known open space: where a route could continue unseen. */
	boolean openUnknown() {
		return openUnknown;
	}

	/** Reads that answered "unknown" so far, repeats included: a rule that read one could not decide on known facts. */
	int unknownReads() {
		return unknownReads;
	}

	/**
	 * Before a check reads on (after {@link #rebind}): notes whether the player learned something new, since the last
	 * {@link #endSlice}, about a cell this view read: seen or touched since, it now reads otherwise (newly seen, or seen
	 * changed). Only facts acquired in between are compared, not every cell read; changes nobody perceived never count.
	 */
	void beginSlice() {
		if (facts == null || stale) return;
		stale = facts.changedSince(stamp, key -> {
			int x = BlockPos.getX(key), y = BlockPos.getY(key), z = BlockPos.getZ(key);
			if (states != null && states.containsKey(key) && !Objects.equals(states.get(key), known.state(x, y, z))) return true;
			byte ord = read.get(key);
			if (ord < 0) return false;
			Cell now = known.cellAt(x, y, z);
			return (now == null ? Cell.UNLOADED : now) != CELL_VALUES[ord];
		});
	}

	/** After a check's reads: the facts its own reads acquired are what it read, not news. */
	void endSlice() {
		if (facts != null) stamp = facts.now();
	}

	/**
	 * False once {@link #beginSlice} found the player had learned something new about a cell this view read: an answer
	 * built on these reads should be checked again.
	 */
	boolean unchanged() {
		return !stale;
	}
}
