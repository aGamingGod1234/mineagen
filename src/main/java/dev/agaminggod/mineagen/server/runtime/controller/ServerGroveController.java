package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.agent.AgentDomainException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.SaplingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * farm job trees: fells grown trees near the middle by mine_vein, plants a sapling where each stood, and plants the
 * saplings carried on open ground, spaced so all of them grow. Logs without natural leaves are a building and stay.
 */
public final class ServerGroveController extends ServerChoreController {
	private static final int UP = 14, DOWN = 4;
	private static final int DEFAULT_TREES = 3;
	/** Leaves cut by hand at most after one tree for its sapling; one in twenty drops one. */
	private static final int MOST_LEAVES = 24;
	private static final int PEEK_TICKS = 20, HIDDEN_LOGS = 8;
	/** Trunk cells in a row nothing at all was seen of, at most, up to the first leaf beside it. */
	private static final int UNSEEN_LOGS = 2;
	/** Trees left with their top hanging before the rest are left standing. */
	private static final int MOST_CUT_IN_PART = 2;
	/** What stands against a post of a house, a pen or a lamp, never against a wild tree. */
	private static final List<String> BUILT = List.of("_planks", "_stairs", "_slab", "_fence", "_fence_gate", "_wall", "_door", "_trapdoor", "glass", "glass_pane", ":cobblestone", "bricks", "torch", "lantern", "_wool", "_bed");
	/** Ticks the head rests on the trunk's place above: a cell not seen is tried again only once a second. */
	private static final int LOOK_UP_TICKS = 24;
	/** How far a leaning trunk is followed out of the area. */
	private static final int PAST_EDGE = 5;
	/** Kinds with branches, whose own leaves hide a second top from below. */
	private static final Set<String> BRANCHING = Set.of("oak", "acacia", "cherry");
	private static final int CROWN_LOOKS = 2;
	/** Of the 75 cells round a crown's top, so many seen make it a look at that crown. */
	private static final int CROWN_CELLS_SEEN = 25;
	private static final int MOST_PARTED = 8;
	private static final Set<String> SOIL = Set.of("minecraft:grass_block", "minecraft:dirt", "minecraft:podzol", "minecraft:coarse_dirt", "minecraft:rooted_dirt", "minecraft:moss_block");

	private static final Set<String> ENDS_JOB = Set.of("AGENT_DEAD", "DAMAGE_TAKEN", "HOSTILE_NEAR", "LAVA_AHEAD", "LAVA_OPENED", "INVENTORY_FULL");

	private final String species;
	private final int asked;
	private final Map<BlockPos, BlockState> logs = new HashMap<>();
	private final Map<BlockPos, BlockState> leaves = new HashMap<>();
	private final Set<BlockPos> saplings = new HashSet<>();
	private final Set<BlockPos> soils = new HashSet<>();
	private ServerVeinController felling;
	private BlockPos base;
	private String kind;
	/** Items that lay round the tree before it was felled: somebody else's. */
	private Set<UUID> lying = Set.of();
	private boolean paused;
	/** Where the body stood in this felling, to go back to after a pause; and how often it went. */
	private Vec3 stood;
	private int backWalks;
	/** The tree whose trunk was cut: what still hangs above it comes down next. */
	private BlockPos cut;
	/** Every log seen to belong to the tree before its first cut or cut from it since: a bent trunk's top hangs beside the shaft, not in it. */
	private final Set<BlockPos> own = new HashSet<>();
	/** Where the body steps back to for a look at the crown; null between looks. */
	private Vec3 crownFrom;
	private int crownLooks, crownTicks, crownsUnseen;
	private boolean crownSeen;
	/** Leaves cut to see what they wrap beside the cut logs; -1 once that is done. */
	private int parted;
	private BlockPos partNext;
	private BlockPos chosen;
	private int lookUps;
	private int looksDown;
	private boolean leftUp;
	/** Whether the trunk's place was seen clear to the top from the highest stand; null until looked. */
	private Boolean top;
	private final TrunkLadder ladder = new TrunkLadder();
	private int climbsFailed;
	/** Cells over the foot in which the trunk can go on: the first one seen before the cut as neither log nor leaf ends it. */
	private int trunkTop = UP;
	private boolean fetched, steppedOff;
	/** Leaves cut to get at one tree. */
	private int opened;
	private BlockPos openedFor;
	private boolean treeSeen;
	/** Looks at the hidden foot of a trunk, in ticks. */
	private final java.util.Map<BlockPos, Integer> peeks = new java.util.HashMap<>();
	private int planted, leavesCut, cutInPart;
	private final List<BlockPos> felled = new ArrayList<>();
	/** The felled tree's place still to be planted, and its species. */
	private BlockPos stump;

	public ServerGroveController(String what, Integer count, BlockPos at, int radius, long timeoutMs, long now, FarmJobs.Hands hands) {
		super(at, radius, timeoutMs, now, hands);
		this.species = FarmPlan.species(what);
		this.asked = count == null ? 0 : count;
	}

	@Override
	void scan(ServerPlayer player) {
		var level = player.level();
		BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
		for (int x = center.getX() - radius; x <= center.getX() + radius; x++) for (int z = center.getZ() - radius; z <= center.getZ() + radius; z++) {
			if (!level.hasChunk(x >> 4, z >> 4)) continue;
			for (int y = center.getY() - DOWN; y <= center.getY() + UP; y++) {
				cursor.set(x, y, z);
				boolean remembered = logs.containsKey(cursor) || leaves.containsKey(cursor) || saplings.contains(cursor) || soils.contains(cursor);
				BlockState live = level.getBlockState(cursor);
				if (!remembered && (live.isAir() || !matters(player, live, cursor))) continue;
				BlockPos at = cursor.immutable();
				BlockState seen = known(player, at);
				if (seen != null) take(player, at, seen);
			}
		}
		scanPastEdge(player);
		// Leaves farther off count only round a trunk seen, up to where its hidden top can be.
		Set<BlockPos> round = new HashSet<>();
		for (BlockPos log : logs.keySet()) if (!logs.containsKey(log.above())) for (int up = 0; up <= HIDDEN_LOGS; up++) {
			round.add(log.above(up));
			for (Direction side : Direction.Plane.HORIZONTAL) round.add(log.above(up).relative(side));
		}
		for (BlockPos at : round) {
			if (leaves.containsKey(at) || logs.containsKey(at) || !level.hasChunk(at.getX() >> 4, at.getZ() >> 4) || !level.getBlockState(at).is(BlockTags.LEAVES)) continue;
			BlockState seen = known(player, at);
			if (seen != null) take(player, at, seen);
		}
	}

	/** Trunks lean out of the area: the logs that go on from its edge belong to the same tree, though no tree is begun out there. */
	private void scanPastEdge(ServerPlayer player) {
		List<BlockPos> edge = new ArrayList<>();
		for (BlockPos log : List.copyOf(logs.keySet())) {
			if (fromCenter(log) > radius) {
				BlockState seen = known(player, log);
				if (seen != null) take(player, log, seen);
			}
			if (fromCenter(log) >= radius && logs.containsKey(log)) edge.add(log);
		}
		for (int i = 0; i < edge.size(); i++) for (BlockPos next : BlockPos.betweenClosed(edge.get(i).offset(-1, -1, -1), edge.get(i).offset(1, 1, 1))) {
			if (fromCenter(next) <= radius || fromCenter(next) > radius + PAST_EDGE || logs.containsKey(next) || !player.level().hasChunk(next.getX() >> 4, next.getZ() >> 4)
					|| !player.level().getBlockState(next).is(BlockTags.LOGS)) continue;
			BlockPos at = next.immutable();
			BlockState seen = known(player, at);
			if (seen == null) continue;
			take(player, at, seen);
			if (logs.containsKey(at)) edge.add(at);
		}
	}

	private int fromCenter(BlockPos at) {
		return Math.max(Math.abs(at.getX() - center.getX()), Math.abs(at.getZ() - center.getZ()));
	}

	/** Live blocks only save sight checks: soil counts under open air, leaves within an arm's reach. */
	private static boolean matters(ServerPlayer player, BlockState live, BlockPos at) {
		if (live.is(BlockTags.LEAVES)) return at.distSqr(player.blockPosition()) <= 49.0D;
		if (live.is(BlockTags.LOGS) || live.getBlock() instanceof SaplingBlock) return speciesOf(live) != null;
		return player.level().getBlockState(at.above()).canBeReplaced() && SOIL.contains(blockId(live));
	}

	private void take(ServerPlayer player, BlockPos at, BlockState seen) {
		logs.remove(at);
		leaves.remove(at);
		saplings.remove(at);
		soils.remove(at);
		String id = blockId(seen);
		if (speciesOf(seen) != null) {
			if (id.endsWith("_log")) logs.put(at, seen);
			else if (id.endsWith("_leaves")) leaves.put(at, seen);
			else saplings.add(at);
		} else if (SOIL.contains(id)) {
			BlockState above = known(player, at.above());
			if (above != null && above.canBeReplaced() && above.getFluidState().isEmpty()) soils.add(at);
		}
	}

	/** The species a log, leaves or sapling belongs to, of the ones this job plants; else null. */
	private static String speciesOf(BlockState state) {
		String id = blockId(state).replace("minecraft:", "");
		for (String end : List.of("_log", "_leaves", "_sapling")) {
			if (!id.endsWith(end)) continue;
			String name = id.substring(0, id.length() - end.length());
			return FarmPlan.SPECIES.contains(name) ? name : null;
		}
		return null;
	}

	@Override
	TickResult next(ServerPlayer player, long now) {
		if (felling != null) return fell(player, now);
		if (cut != null) return cutRest(player, now);
		if (stump != null) return replant(player, now);
		// Up on its own logs with no way down: nothing else is begun from there.
		if (leftUp && ladder.carries(player)) return null;
		int most = asked > 0 ? asked : DEFAULT_TREES;
		if (felled.size() < most && cutInPart < MOST_CUT_IN_PART) {
			BlockPos tree = nearestTree(player);
			if (tree != null) {
				treeSeen = true;
				return start(player, tree, now);
			}
		}
		// Trees asked for are looked for from elsewhere before the ground is planted over.
		if (canLookOn(player)) return null;
		// Saplings left over make the grove bigger, up to the asked number of trees standing or planted.
		if (planted < most) {
			String held = species != null ? species : heldSpecies(player);
			if (held != null && slotOf(player, item(sapling(held))) >= 0) {
				BlockPos spot = openSpot(player);
				if (spot != null) return plant(player, spot, held, now);
			}
		}
		return null;
	}

	private BlockPos nearestTree(ServerPlayer player) {
		// One tree is seen through: from beside it another may look nearer.
		if (chosen != null && !skipped.containsKey(chosen) && logs.containsKey(chosen) && !logs.containsKey(chosen.below()) && natural(player, chosen)) return chosen;
		return chosen = logs.keySet().stream().filter(at -> !skipped.containsKey(at) && fromCenter(at) <= radius && !logs.containsKey(at.below())
						&& (species == null || species.equals(speciesOf(logs.get(at)))))
				.filter(at -> {
					BlockState soil = known(player, at.below());
					return soil == null ? player.position().distanceTo(Vec3.atCenterOf(at)) > 3.0D : SOIL.contains(blockId(soil));
				})
				.sorted(Comparator.comparingDouble(at -> at.distSqr(player.blockPosition()))).filter(at -> !branch(player, at) && natural(player, at)).findFirst().orElse(null);
	}

	/** Whether this lowest log of a column hangs on a trunk that goes on lower down, on no ground of its own. */
	private boolean branch(ServerPlayer player, BlockPos at) {
		return known(player, at.below()) == null && VeinPlan.component(List.of(at), VeinPlan.family(blockId(logs.get(at))),
				log -> logs.containsKey(log) ? blockId(logs.get(log)) : null, VeinPlan.MAX_BLOCKS).stream().anyMatch(log -> log.getY() < at.getY());
	}

	/** Leaves nobody placed by hand hang on the tree's own trunk, whose upper logs they often hide. */
	private boolean natural(ServerPlayer player, BlockPos foot) {
		String of = speciesOf(logs.get(foot));
		List<BlockPos> tree = VeinPlan.component(List.of(foot), VeinPlan.family(blockId(logs.get(foot))),
				at -> logs.containsKey(at) ? blockId(logs.get(at)) : null, VeinPlan.MAX_BLOCKS);
		if (leafy(tree, of)) return tree.stream().noneMatch(log -> built(player, log));
		BlockPos top = foot;
		while (logs.containsKey(top.above())) top = top.above();
		for (int up = 1; up <= UNSEEN_LOGS + 1; up++) {
			BlockPos at = top.above(up);
			if (grown(leaves.get(at), of)) return tree.stream().noneMatch(log -> built(player, log));
			// A trunk goes on only through what was not seen; a roof or open air ends it.
			BlockState seen = known(player, at);
			if (seen != null && !seen.is(BlockTags.LEAVES) || built(player, at)) return false;
			for (Direction side : Direction.Plane.HORIZONTAL) if (grown(leaves.get(at.relative(side)), of)) return tree.stream().noneMatch(log -> built(player, log));
		}
		return false;
	}

	private boolean leafy(Collection<BlockPos> tree, String of) {
		return tree.stream().anyMatch(log -> Direction.stream().anyMatch(side -> grown(leaves.get(log.relative(side)), of)));
	}

	private static boolean built(ServerPlayer player, BlockPos log) {
		return Direction.Plane.HORIZONTAL.stream().map(side -> known(player, log.relative(side)))
				.anyMatch(beside -> beside != null && !beside.isAir() && BUILT.stream().anyMatch(blockId(beside)::endsWith));
	}

	private static boolean grown(BlockState leaf, String of) {
		return leaf != null && of.equals(speciesOf(leaf)) && !leaf.getValue(LeavesBlock.PERSISTENT);
	}

	private TickResult start(ServerPlayer player, BlockPos tree, long now) {
		// Grass or leaves often hide the lowest logs until the body looks down at them from nearby.
		if (known(player, tree.below()) == null && Vec3.atCenterOf(tree).subtract(player.position()).horizontalDistance() <= 4.0D) {
			int ticks = peeks.merge(tree, 1, Integer::sum);
			if (ticks <= PEEK_TICKS) {
				ServerLookController.turnToward(player, Vec3.atCenterOf(tree.below()));
				if (ticks % 5 == 0) scan(player);
				return running();
			}
		}
		if (!tree.equals(openedFor)) {
			openedFor = tree;
			opened = 0;
		}
		boolean inReach = VeinPlan.reachable(player.getEyePosition(), tree, player.blockInteractionRange());
		if (!inReach || sight(player, tree, null) == null) {
			BlockPos leaf = inReach ? inTheWay(player, tree) : null;
			if (leaf != null) return cutAway(player, leaf, now);
			int tries = walksFor(tree);
			if (tries >= 3) {
				skip(tree, "not in reach from beside it");
				return running();
			}
			Vec3 ground = beside(player, tree, tries);
			return ground != null ? walkTo(player, tree, ground, 0.6D, now) : walkTo(player, tree, Vec3.atBottomCenterOf(tree), 2.5D - tries * 0.5D, now);
		}
		// Known to stand on the ground, not on a wall.
		BlockState soil = known(player, tree.below());
		if (soil != null && !SOIL.contains(blockId(soil))) {
			skip(tree, "it does not stand on soil");
			return running();
		}
		// Low branches: a place to stand beside the trunk is cut free of leaves first.
		BlockPos branch = branchBeside(player, tree);
		if (branch != null) return cutAway(player, branch, now);
		// The last word on whose tree it is, with the trunk in view.
		if (!ServerLookController.turnToward(player, Vec3.atCenterOf(tree))) return running();
		List<BlockPos> whole = VeinPlan.component(List.of(tree), VeinPlan.family(blockId(logs.get(tree))), at -> logs.containsKey(at) ? blockId(logs.get(at)) : null, VeinPlan.MAX_BLOCKS);
		if (whole.stream().anyMatch(log -> built(player, log))) {
			skip(tree, "it stands against something built");
			return running();
		}
		trunkTop = 0;
		while (trunkTop < UP) {
			BlockState seen = known(player, tree.above(trunkTop + 1));
			if (seen != null && !seen.is(BlockTags.LOGS) && !seen.is(BlockTags.LEAVES)) break;
			trunkTop++;
		}
		base = tree;
		own.clear();
		own.addAll(whole);
		stood = null;
		kind = speciesOf(logs.get(tree));
		lying = java.util.stream.Stream.concat(java.util.stream.Stream.of(base), Direction.Plane.HORIZONTAL.stream().map(side -> base.relative(side, 2)))
				.flatMap(at -> itemsNear(player, at).stream()).map(net.minecraft.world.entity.Entity::getUUID).collect(Collectors.toSet());
		felling = new ServerVeinController(tree, VeinPlan.MAX_BLOCKS, remaining(now), now, hands::breakBlock);
		if (climbable(tree)) felling.leavesTop();
		return fell(player, now);
	}

	/** One slim trunk no higher than the ladder reaches: what mine_vein leaves hanging is taken from it. */
	private boolean climbable(BlockPos foot) {
		return VeinPlan.component(List.of(foot), VeinPlan.family(blockId(logs.get(foot))), at -> logs.containsKey(at) ? blockId(logs.get(at)) : null, VeinPlan.MAX_BLOCKS).stream()
				.allMatch(log -> Math.max(Math.abs(log.getX() - foot.getX()), Math.abs(log.getZ() - foot.getZ())) <= 2 && log.getY() - foot.getY() <= 5 + TrunkLadder.MOST_RUNGS);
	}

	/** Seen ground in reach of a trunk, nearest to it first, whose lowest seen log can hang well above it; the {@code next}-best on a retry. */
	private static Vec3 beside(ServerPlayer player, BlockPos tree, int next) {
		List<BlockPos> stands = new ArrayList<>();
		for (int dy = 1; dy >= -HIDDEN_LOGS; dy--) for (int dx = -4; dx <= 4; dx++) for (int dz = -4; dz <= 4; dz++) {
			if (dx == 0 && dz == 0) continue;
			BlockPos feet = tree.offset(dx, dy, dz);
			// Under low branches the only stand is out past them; from there they are cut.
			if (Math.max(Math.abs(dx), Math.abs(dz)) > 2 && !VeinPlan.reachable(Vec3.atBottomCenterOf(feet).add(0.0D, player.getEyeHeight(), 0.0D), tree, player.blockInteractionRange() - 0.5D)) continue;
			if (stands(player, feet)) stands.add(feet);
		}
		stands.sort(Comparator.comparingDouble(feet -> 3.0D * (Math.abs(feet.getX() - tree.getX()) + Math.abs(feet.getZ() - tree.getZ()))
				+ Math.sqrt(feet.distToCenterSqr(player.position()))));
		return stands.isEmpty() ? null : Vec3.atBottomCenterOf(stands.get(Math.min(next * 2, stands.size() - 1)));
	}

	/** The seen leaf or grass that hides a block in reach; null when something else does. */
	private BlockPos inTheWay(ServerPlayer player, BlockPos at) {
		if (opened >= MOST_LEAVES) return null;
		var hit = player.level().clip(new ClipContext(player.getEyePosition(), Vec3.atCenterOf(at), ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
		if (hit.getType() != HitResult.Type.BLOCK || hit.getBlockPos().equals(at) || skipped.containsKey(hit.getBlockPos())) return null;
		BlockState state = known(player, hit.getBlockPos());
		return state != null && cutsFree(state) && VeinPlan.reachable(player.getEyePosition(), hit.getBlockPos(), player.blockInteractionRange())
				? hit.getBlockPos().immutable() : null;
	}

	private static boolean cutsFree(BlockState state) {
		return state.is(BlockTags.LEAVES) ? !state.getValue(LeavesBlock.PERSISTENT) : state.canBeReplaced() && state.getFluidState().isEmpty() && !state.isAir();
	}

	/** A leaf in reach that fills the only places to stand beside a trunk; null when one is open or none can be opened. */
	private BlockPos branchBeside(ServerPlayer player, BlockPos tree) {
		BlockPos leaf = null;
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockPos feet = tree.relative(side);
			if (stands(player, feet)) return null;
			BlockState floor = known(player, feet.below());
			if (leaf != null || floor != null && !floor.isFaceSturdy(player.level(), feet.below(), Direction.UP)) continue;
			for (BlockPos at : List.of(feet.above(), feet)) {
				if (open(player, at)) continue;
				BlockState state = known(player, at);
				if (state != null && (!state.is(BlockTags.LEAVES) || !cutsFree(state)) || opened >= MOST_LEAVES || skipped.containsKey(at)
						|| !VeinPlan.reachable(player.getEyePosition(), at, player.blockInteractionRange())) break;
				// Often the branch's outer leaves hide the one beside the trunk: those go first.
				leaf = state != null && sight(player, at, null) != null ? at : inTheWay(player, at);
				break;
			}
		}
		return leaf;
	}

	/** Turns to a leaf in the way and cuts it. */
	private TickResult cutAway(ServerPlayer player, BlockPos leaf, long now) {
		Vec3 aim = sight(player, leaf, null);
		if (aim == null) {
			skip(leaf, "not in sight");
			return running();
		}
		if (!ServerLookController.turnToward(player, aim)) return running();
		opened++;
		return startBreak(player, leaf, now);
	}

	private TickResult fell(ServerPlayer player, long now) {
		if (paused) {
			// Something else held the body: the same felling goes on from where it stood, under the logs it still has to reach.
			felling.pausedBefore(player);
			if (stood != null && player.position().distanceTo(stood) > 0.5D && backWalks < 2) {
				backWalks++;
				return walkTo(player, "back to " + cell(base) + " " + backWalks, stood, 0.3D, now);
			}
			paused = false;
			backWalks = 0;
		}
		TickResult result = felling.tick(player, now);
		own.addAll(felling.cutSoFar());
		if (player.onGround()) stood = player.position();
		if (result.state() == State.RUNNING) return running();
		if (result.state() != State.SUCCEEDED) {
			// A hit, a mob, lava or a full bag ends the job; anything else is this tree's own trouble.
			if (ENDS_JOB.contains(result.reasonCode())) return stop(player, result.reasonCode(), result.message());
			felling.cancel(player);
			felling = null;
			scan(player);
			BlockState foot = known(player, base);
			if (foot == null || foot.is(BlockTags.LOGS)) {
				skip(base, result.reasonCode() + ": " + result.message());
				return running();
			}
		} else {
			felling.cancel(player);
			felling = null;
		}
		cut = base;
		crownFrom = null;
		crownLooks = 0;
		crownSeen = false;
		parted = 0;
		partNext = null;
		lookUps = 0;
		looksDown = 0;
		top = null;
		climbsFailed = 0;
		fetched = false;
		steppedOff = false;
		ladder.rungs.clear();
		opened = 0;
		backWalks = 0;
		return running();
	}

	/**
	 * What still hangs over the cut trunk: looks up its place, takes down the logs in reach, lowest first, steps up on logs of
	 * the tree for those higher, and takes these away again on the way down.
	 */
	private TickResult cutRest(ServerPlayer player, long now) {
		if (ladder.climbing()) {
			switch (ladder.climb(player, hands)) {
				case UP -> { lookUps = 0; top = null; }
				case FAILED -> climbsFailed++;
				default -> { }
			}
			return running();
		}
		if (crownFrom != null) return lookAtCrown(player);
		boolean up = ladder.carries(player);
		if (up && !player.onGround()) return running();
		List<BlockPos> hanging = hanging(player);
		List<BlockPos> toCut = new ArrayList<>(up ? List.of() : ladder.rungs);
		toCut.addAll(hanging);
		for (BlockPos log : toCut) {
			if (skipped.containsKey(log) || !inReach(player, log)) continue;
			Vec3 aim = sight(player, log, null);
			BlockPos leaf = aim == null ? inTheWay(player, log) : null;
			if (aim == null && leaf == null) continue;
			lookUps = 0;
			top = null;
			if (leaf != null) return cutAway(player, leaf, now);
			return ServerLookController.turnToward(player, aim) ? startBreak(player, log, now) : running();
		}
		Vec3 under = Vec3.atBottomCenterOf(cut);
		boolean inPlace = player.position().subtract(under).horizontalDistance() <= 0.35D;
		if (!up && !inPlace && backWalks < 2) {
			// The trunk hid the ground it stood on: no walk goes there before it is seen.
			if (known(player, cut.below()) == null && looksDown < LOOK_UP_TICKS) {
				if (ServerLookController.turnToward(player, under)) looksDown++;
				return running();
			}
			backWalks++;
			// Its own logs may still stand there, left by a pause.
			Vec3 beside = ladder.rungs.isEmpty() ? null : beside(player, cut, 0);
			return walkTo(player, "under " + cell(cut) + " " + backWalks, beside == null ? under : beside, beside == null ? 0.3D : 0.6D, now);
		}
		// Once nothing more was found from the highest stand it only goes down.
		if (top == null && inPlace && player.onGround() && climbsFailed < 2 && ladder.rungs.size() < TrunkLadder.MOST_RUNGS
				&& hanging.stream().anyMatch(log -> !skipped.containsKey(log) && !inReach(player, log))) {
			BlockPos over = player.blockPosition().above(2);
			BlockState head = known(player, over);
			if (head != null && head.is(BlockTags.LEAVES) && cutsFree(head) && !skipped.containsKey(over) && opened < MOST_LEAVES && sight(player, over, null) != null)
				return cutAway(player, over, now);
			if (open(player, over)) {
				if (hold(player, item("minecraft:" + kind + "_log"))) {
					ladder.climb(player, hands);
					return running();
				}
				// The cut logs lie round the trunk.
				if (!fetched) {
					fetched = true;
					backWalks = 0;
					witnessFelled(player);
					if (collectDrops(player, now)) return running();
				}
			}
		}
		if (lookUps < LOOK_UP_TICKS) {
			if (ServerLookController.turnToward(player, Vec3.atCenterOf(cut.above(HIDDEN_LOGS + ladder.rungs.size()))) && ++lookUps % 6 == 0) scan(player);
			return running();
		}
		if (top == null) top = hanging.isEmpty() && topSeen(player, up ? player.blockPosition() : cut);
		if (top && inPlace && parted >= 0 && BRANCHING.contains(kind)) {
			// The same leaf until it is cut: what is seen changes while the view turns.
			if (partNext == null && parted < MOST_PARTED) {
				partNext = wrapping(player);
				if (partNext != null) parted++;
			}
			if (partNext != null) {
				BlockPos leaf = partNext;
				BlockState still = skipped.containsKey(leaf) ? null : known(player, leaf);
				if (still != null && cutsFree(still)) return cutAway(player, leaf, now);
				partNext = null;
				return running();
			}
			// One more look up through what was opened.
			if (parted > 0) {
				top = null;
				lookUps = 0;
			}
			parted = -1;
			return running();
		}
		if (up) {
			BlockPos rung = ladder.rungs.getLast();
			Vec3 aim = skipped.containsKey(rung) ? null : sight(player, rung, null);
			if (aim != null) return ServerLookController.turnToward(player, aim) ? startBreak(player, rung, now) : running();
			// Not from above: a low step is left and cut from beside.
			Vec3 off = ladder.rungs.size() <= 3 && !steppedOff ? beside(player, cut, 0) : null;
			if (off != null) {
				steppedOff = true;
				ladder.rungs.forEach(skipped::remove);
				return walkTo(player, "off " + cell(cut), off, 0.6D, now);
			}
		}
		boolean clear = top && ladder.rungs.isEmpty();
		if (clear && BRANCHING.contains(kind) && crownLooks < CROWN_LOOKS) {
			crownFrom = crownStand(player);
			crownTicks = 0;
			if (crownFrom != null) return walkTo(player, "look at the crown over " + cell(cut) + " " + crownLooks, crownFrom, 1.0D, now);
		}
		int left = hanging.size() + ladder.rungs.size();
		cut = null;
		if (clear) return felledOne(player);
		witnessFelled(player);
		// Still up on its own logs: no other tree is begun from there.
		cutInPart = up ? MOST_CUT_IN_PART : cutInPart + 1;
		leftUp = up;
		skip(base, left == 0 ? "its trunk was cut, but not seen to the top" : "cut only in part, " + left + " log(s) still stand or hang there");
		return running();
	}

	/** A leaf in reach that hides a cell right beside or above a cut log, where a branch would go on; null when every such cell is seen. */
	private BlockPos wrapping(ServerPlayer player) {
		return own.stream().sorted(Comparator.<BlockPos>comparingInt(BlockPos::getY).reversed())
				.flatMap(log -> BlockPos.betweenClosedStream(log.offset(-1, 0, -1), log.offset(1, 1, 1)).map(BlockPos::immutable))
				.filter(at -> at.getY() > cut.getY() + 1 && !own.contains(at) && known(player, at) == null)
				.map(at -> inTheWay(player, at)).filter(java.util.Objects::nonNull).findFirst().orElse(null);
	}

	/** Seen ground a few steps off the cut trunk, near the body for the first look, across from it for the second. */
	private Vec3 crownStand(ServerPlayer player) {
		Comparator<BlockPos> near = Comparator.comparingDouble(feet -> feet.distToCenterSqr(player.position()));
		return BlockPos.betweenClosedStream(cut.offset(-6, -2, -6), cut.offset(6, 2, 6)).map(BlockPos::immutable)
				.filter(feet -> {
					double off = Math.hypot(feet.getX() - cut.getX(), feet.getZ() - cut.getZ());
					return off >= 4.0D && off <= 6.5D && stands(player, feet);
				}).min(crownLooks == 0 ? near : near.reversed()).map(Vec3::atBottomCenterOf).orElse(null);
	}

	/** Looks from outside at where the crown was; logs found there are cut like the others. */
	private TickResult lookAtCrown(ServerPlayer player) {
		int height = own.stream().mapToInt(BlockPos::getY).max().orElse(cut.getY()) - cut.getY();
		if (ServerLookController.turnToward(player, Vec3.atCenterOf(cut.above(height))) && ++crownTicks % 6 == 0) scan(player);
		if (crownTicks < LOOK_UP_TICKS) return running();
		// A hill or another tree may stand before it: then nothing was seen that says it is clear.
		BlockPos crown = cut.above(height);
		crownSeen |= BlockPos.betweenClosedStream(crown.offset(-2, -1, -2), crown.offset(2, 1, 2)).filter(at -> known(player, at) != null).count() >= CROWN_CELLS_SEEN;
		crownFrom = null;
		crownLooks++;
		if (hanging(player).isEmpty()) {
			// Straight to the next look, or done: nothing calls the body back under the tree.
			backWalks = 2;
			lookUps = LOOK_UP_TICKS;
			top = true;
		} else {
			backWalks = 0;
			lookUps = 0;
			top = null;
		}
		return running();
	}

	/** The crosshair's own reach, without mine_vein's margin: a seventh log hangs just inside it. */
	private static boolean inReach(ServerPlayer player, BlockPos at) {
		return VeinPlan.reachable(player.getEyePosition(), at, player.blockInteractionRange() + VeinPlan.REACH_MARGIN / 2.0D);
	}

	/** Whether the trunk's place is seen open from here up to its crown or the sky. */
	private boolean topSeen(ServerPlayer player, BlockPos from) {
		for (int up = 0; from.getY() + up <= cut.getY() + trunkTop; up++) {
			BlockState state = known(player, from.above(up));
			if (state == null || state.is(BlockTags.LOGS)) return false;
			if (!state.canBeReplaced()) return true;
		}
		return true;
	}

	/** Seen logs that belonged to the cut trunk, lowest first; a tree beside it on its own foot is not one, nor is a beam off to the side no leaf hangs on. */
	private List<BlockPos> hanging(ServerPlayer player) {
		Set<BlockPos> mine = Set.copyOf(joined(own));
		List<BlockPos> from = new ArrayList<>(own);
		for (int up = 0; up <= trunkTop; up++) from.add(cut.above(up));
		return joined(from).stream().filter(log -> !ladder.rungs.contains(log) && !built(player, log)).filter(log -> {
			boolean low = log.getY() <= cut.getY() + trunkTop + 1;
			if (log.getX() == cut.getX() && log.getZ() == cut.getZ()) return mine.contains(log) || log.getY() <= cut.getY() + trunkTop;
			if (footed(player, log)) return false;
			List<BlockPos> part = joined(List.of(log));
			return mine.contains(log) && part.stream().noneMatch(at -> footed(player, at))
					|| low && (part.stream().anyMatch(at -> at.getX() == cut.getX() && at.getZ() == cut.getZ() && at.getY() <= cut.getY() + trunkTop) || leafy(part, kind));
		}).sorted(Comparator.comparingInt(BlockPos::getY)).toList();
	}

	/** Whether a log beside the cut trunk is part of a column that stands on the ground, or may. */
	private boolean footed(ServerPlayer player, BlockPos log) {
		if (log.getX() == cut.getX() && log.getZ() == cut.getZ()) return false;
		BlockPos foot = log;
		while (logs.containsKey(foot.below())) foot = foot.below();
		BlockState soil = known(player, foot.below());
		return foot.getY() <= cut.getY() + 1 || soil != null && SOIL.contains(blockId(soil));
	}

	/** Logs that hang together with these, the ones set to stand on left out. */
	private List<BlockPos> joined(Collection<BlockPos> from) {
		return VeinPlan.component(from, VeinPlan.family("minecraft:" + kind + "_log"),
				at -> logs.containsKey(at) && !ladder.rungs.contains(at) ? blockId(logs.get(at)) : null, VeinPlan.MAX_BLOCKS);
	}

	private void witnessFelled(ServerPlayer player) {
		for (Direction side : Direction.Plane.HORIZONTAL) witness(player, base.relative(side, 2), lying);
		witness(player, base, lying);
		scan(player);
	}

	private TickResult felledOne(ServerPlayer player) {
		witnessFelled(player);
		felled.add(base);
		if (BRANCHING.contains(kind) && !crownSeen) crownsUnseen++;
		leavesCut = 0;
		stump = base;
		clicked(player, true);
		return running();
	}

	/** A sapling where the tree stood: a carried one, else one from its leaves. */
	private TickResult replant(ServerPlayer player, long now) {
		if (slotOf(player, item(sapling(kind))) < 0) {
			if (collectDrops(player, now)) return running();
			if (leavesCut < MOST_LEAVES) {
				BlockPos leaf = leaves.keySet().stream().filter(at -> !skipped.containsKey(at) && grown(leaves.get(at), kind)
								&& VeinPlan.reachable(player.getEyePosition(), at, player.blockInteractionRange()) && sight(player, at, null) != null)
						.min(Comparator.comparingDouble(at -> at.distSqr(player.blockPosition()))).orElse(null);
				if (leaf != null) {
					if (!ServerLookController.turnToward(player, sight(player, leaf, null))) return running();
					return startBreak(player, leaf, now);
				}
			}
			skip(stump, "no " + kind + " sapling to plant there; its leaves drop some within a few minutes");
			stump = null;
			return running();
		}
		BlockPos at = stump;
		if (skipped.containsKey(at.below()) || saplings.contains(at)) {
			stump = null;
			return running();
		}
		return plant(player, at.below(), kind, now);
	}

	@Override
	void broke(ServerPlayer player, BlockPos at) {
		if (logs.remove(at) != null && cut != null) own.add(at.immutable());
		ladder.rungs.remove(at);
		if (leaves.remove(at) != null && stump != null) leavesCut++;
	}

	private TickResult plant(ServerPlayer player, BlockPos soil, String of, long now) {
		BlockPos at = soil.above();
		BlockState above = known(player, at);
		if (above != null && !above.isAir()) {
			if (!above.canBeReplaced() || skipped.containsKey(at)) {
				soils.remove(soil);
				skip(soil, "something stands on it");
				return running();
			}
			Vec3 grass = sight(player, at, null);
			if (grass != null && VeinPlan.reachable(player.getEyePosition(), at, player.blockInteractionRange()))
				return ServerLookController.turnToward(player, grass) ? startBreak(player, at, now) : running();
		}
		Vec3 aim = VeinPlan.reachable(player.getEyePosition(), soil, player.blockInteractionRange()) ? sight(player, soil, Direction.UP) : null;
		if (aim == null) {
			int tries = walksFor(soil);
			if (tries >= 3) {
				skip(soil, "not in reach and sight");
				return running();
			}
			return walkTo(player, soil, Vec3.atBottomCenterOf(at), 2.5D - tries * 0.75D, now);
		}
		if (!hold(player, item(sapling(of)))) {
			skip(soil, "no sapling in hand");
			return running();
		}
		if (!readyToClick(player, aim)) return running();
		String refused = null;
		try {
			hands.useBlock(player, soil, Direction.UP);
		} catch (AgentDomainException no) {
			refused = no.code();
		}
		boolean stands = blockId(player.level().getBlockState(at)).equals(sapling(of));
		clicked(player, stands);
		if (stands) {
			planted++;
			saplings.add(at);
			soils.remove(soil);
		} else skip(soil, refused == null ? "it did not take the sapling" : refused);
		return running();
	}

	/** Open soil far enough from every tree and sapling, with room above; nearest to the middle, so the grove stays together. */
	private BlockPos openSpot(ServerPlayer player) {
		Collection<BlockPos> trees = new ArrayList<>(saplings);
		for (BlockPos log : logs.keySet()) if (!logs.containsKey(log.below())) trees.add(log);
		return soils.stream().filter(at -> !skipped.containsKey(at) && FarmPlan.spaced(at, trees))
				.sorted(Comparator.comparingDouble(at -> at.distSqr(center))).filter(at -> headroom(player, at)).findFirst().orElse(null);
	}

	private static boolean headroom(ServerPlayer player, BlockPos soil) {
		for (int up = 1; up <= FarmPlan.TREE_HEADROOM; up++) {
			BlockState above = known(player, soil.above(up));
			if (above != null && !above.canBeReplaced()) return false;
		}
		return true;
	}

	private String heldSpecies(ServerPlayer player) {
		return FarmPlan.SPECIES.stream().filter(name -> slotOf(player, item(sapling(name))) >= 0)
				.max(Comparator.comparingInt(name -> carried(player, item(sapling(name))))).orElse(null);
	}

	private static String sapling(String species) {
		return "minecraft:" + species + "_sapling";
	}

	@Override
	public void resumed(ServerPlayer player) {
		super.resumed(player);
		paused = felling != null;
		if (cut == null) return;
		dropBreak(player);
		ladder.stop();
		top = null;
		backWalks = 0;
		lookUps = 0;
		looksDown = 0;
	}

	@Override
	public void cancel(ServerPlayer player) {
		if (felling != null) felling.cancel(player);
		felling = null;
		ladder.stop();
		super.cancel(player);
	}

	@Override
	TickResult finish(ServerPlayer player, long now) {
		if (felled.isEmpty() && planted == 0) return TickResult.failed("NO_TREES", "No grown " + (species == null ? "tree" : species)
				+ " to fell and no sapling to plant within " + radius + " blocks of " + cell(center) + leftAlone(), 0.0D);
		String text = facts(player) + String.format(Locale.ROOT, " in %.0f s; %d sapling(s) growing here", seconds(now), saplings.size()) + leftAlone();
		if (felled.isEmpty() && !treeSeen) text += "; no grown tree seen here to fell";
		// Trees that stand here but were not felled are not made up for by saplings planted beside them.
		return asked > felled.size() && (!felled.isEmpty() || treeSeen || planted < asked)
				? TickResult.failed("NO_TREES", "Felled " + felled.size() + " of " + asked + "; " + text, progress())
				: TickResult.succeeded("FARM_TENDED", text);
	}

	@Override
	String facts(ServerPlayer player) {
		List<String> rows = new ArrayList<>();
		if (!felled.isEmpty()) rows.add("felled " + felled.size() + " tree(s) at " + felled.stream().map(ServerChoreController::cell).collect(Collectors.joining(" and "))
				+ (crownsUnseen == 0 ? "" : " (" + crownsUnseen + " of them not looked at up to the crown: a branch may still hang there)"));
		if (cut != null || felling != null && !player.level().getBlockState(base).is(BlockTags.LOGS)) rows.add("the tree at " + cell(base) + " is cut only in part"
				+ (ladder.rungs.isEmpty() ? "" : ", " + ladder.rungs.size() + " log(s) set to stand on still there"));
		if (cut == null && leftUp && ladder.carries(player)) rows.add("the body still stands on " + ladder.rungs.size() + " log(s) it set at " + cell(ladder.rungs.getFirst()));
		if (planted > 0) rows.add("planted " + planted + " sapling(s)");
		return String.join(", ", rows);
	}

	@Override
	boolean wantsMore(ServerPlayer player) {
		return cutInPart < MOST_CUT_IN_PART && (asked > 0 ? felled.size() < asked : felled.isEmpty() && planted == 0 && heldSpecies(player) == null);
	}

	@Override
	double progress() {
		return Math.min(0.99D, (felled.size() + planted) / (2.0D * (asked > 0 ? asked : DEFAULT_TREES)));
	}
}
