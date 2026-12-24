package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.server.runtime.TargetSightline;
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
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

/**
 * farm job trees: fells grown trees near the middle by mine_vein, plants a sapling where each stood, and plants the
 * saplings carried on open ground, spaced so all of them grow. Logs without natural leaves are a building and stay.
 */
public final class ServerGroveController extends ServerChoreController {
	private static final int UP = 10, DOWN = 4;
	private static final int DEFAULT_TREES = 3;
	/** Leaves cut by hand at most after one tree for its sapling; one in twenty drops one. */
	private static final int MOST_LEAVES = 24;
	private static final int PEEK_TICKS = 20, HIDDEN_LOGS = 8;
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
	private boolean strayed;
	private boolean treeSeen;
	/** Looks at the hidden foot of a trunk, in ticks. */
	private final java.util.Map<BlockPos, Integer> peeks = new java.util.HashMap<>();
	private int felled, planted, leavesCut;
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
	}

	/** Live blocks only save sight checks: leaves count beside a log or within an arm's reach, soil under open air. */
	private static boolean matters(ServerPlayer player, BlockState live, BlockPos at) {
		if (live.is(BlockTags.LEAVES)) {
			if (at.distSqr(player.blockPosition()) <= 49.0D) return true;
			for (Direction side : Direction.values()) if (player.level().getBlockState(at.relative(side)).is(BlockTags.LOGS)) return true;
			return false;
		}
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
		if (stump != null) return replant(player, now);
		int most = asked > 0 ? asked : DEFAULT_TREES;
		if (felled < most) {
			BlockPos tree = nearestTree(player);
			if (tree != null) {
				treeSeen = true;
				return start(player, tree, now);
			}
		}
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
		return logs.keySet().stream().filter(at -> !skipped.containsKey(at) && !logs.containsKey(at.below()) && natural(at)
						&& (species == null || species.equals(speciesOf(logs.get(at)))))
				.filter(at -> {
					BlockState soil = known(player, at.below());
					return soil == null ? player.position().distanceTo(Vec3.atCenterOf(at)) > 3.0D : SOIL.contains(blockId(soil));
				})
				.min(Comparator.comparingDouble(at -> at.distSqr(player.blockPosition()))).orElse(null);
	}

	/** Leaves nobody placed by hand hang on the tree's own logs. */
	private boolean natural(BlockPos foot) {
		String of = speciesOf(logs.get(foot));
		List<BlockPos> tree = VeinPlan.component(List.of(foot), VeinPlan.family(blockId(logs.get(foot))),
				at -> logs.containsKey(at) ? blockId(logs.get(at)) : null, VeinPlan.MAX_BLOCKS);
		for (BlockPos log : tree) for (Direction side : Direction.values()) {
			BlockState leaf = leaves.get(log.relative(side));
			if (leaf != null && of.equals(speciesOf(leaf)) && !leaf.getValue(LeavesBlock.PERSISTENT)) return true;
		}
		return false;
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
		if (!VeinPlan.reachable(player.getEyePosition(), tree, player.blockInteractionRange()) || sight(player, tree, null) == null) {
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
		base = tree;
		stood = null;
		strayed = false;
		kind = speciesOf(logs.get(tree));
		lying = java.util.stream.Stream.concat(java.util.stream.Stream.of(base), Direction.Plane.HORIZONTAL.stream().map(side -> base.relative(side, 2)))
				.flatMap(at -> itemsNear(player, at).stream()).map(net.minecraft.world.entity.Entity::getUUID).collect(Collectors.toSet());
		felling = new ServerVeinController(tree, VeinPlan.MAX_BLOCKS, remaining(now), now, hands::breakBlock);
		return fell(player, now);
	}

	/** Seen ground to stand on beside a trunk, whose lowest seen log can hang well above it; the {@code next}-best on a retry. */
	private static Vec3 beside(ServerPlayer player, BlockPos tree, int next) {
		List<BlockPos> stands = new ArrayList<>();
		for (int dy = 1; dy >= -HIDDEN_LOGS; dy--) for (int dx = -2; dx <= 2; dx++) for (int dz = -2; dz <= 2; dz++) {
			if (dx == 0 && dz == 0) continue;
			BlockPos feet = tree.offset(dx, dy, dz);
			BlockState floor = known(player, feet.below());
			if (floor == null || !floor.isFaceSturdy(player.level(), feet.below(), Direction.UP)) continue;
			if (open(player, feet) && open(player, feet.above())) stands.add(feet);
		}
		stands.sort(Comparator.comparingDouble(feet -> 3.0D * (Math.abs(feet.getX() - tree.getX()) + Math.abs(feet.getZ() - tree.getZ()))
				+ Math.sqrt(feet.distToCenterSqr(player.position()))));
		return stands.isEmpty() ? null : Vec3.atBottomCenterOf(stands.get(Math.min(next * 2, stands.size() - 1)));
	}

	private static boolean open(ServerPlayer player, BlockPos at) {
		BlockState state = known(player, at);
		return state != null && state.getFluidState().isEmpty() && state.getCollisionShape(player.level(), at).isEmpty();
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
			strayed |= stood != null && player.position().distanceTo(stood) > 1.5D;
		}
		TickResult result = felling.tick(player, now);
		if (player.onGround()) stood = player.position();
		if (result.state() == State.RUNNING) return running();
		if (result.state() != State.SUCCEEDED) {
			// A hit, a mob, lava or a full bag ends the job; anything else is this tree's own trouble.
			if (ENDS_JOB.contains(result.reasonCode())) return stop(player, result.reasonCode(), result.message());
			felling.cancel(player);
			felling = null;
			scan(player);
			skip(base, result.reasonCode() + ": " + result.message());
			return running();
		}
		if (strayed) {
			// It could not get back under the tree, so the cut may have ended with logs still hanging there.
			scan(player);
			BlockPos hangs = logs.keySet().stream().filter(at -> at.getX() == base.getX() && at.getZ() == base.getZ() && at.getY() > base.getY()).findFirst().orElse(null);
			if (hangs != null) {
				felling.cancel(player);
				felling = null;
				skip(base, "cut only in part, logs still hang at " + cell(hangs));
				return running();
			}
		}
		return felledOne(player);
	}

	private TickResult felledOne(ServerPlayer player) {
		felling.cancel(player);
		felling = null;
		for (Direction side : Direction.Plane.HORIZONTAL) witness(player, base.relative(side, 2), lying);
		witness(player, base, lying);
		scan(player);
		felled++;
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
				BlockPos leaf = leaves.keySet().stream().filter(at -> !skipped.containsKey(at) && kind.equals(speciesOf(leaves.get(at)))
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
		if (leaves.remove(at) != null) leavesCut++;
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

	private static Vec3 sight(ServerPlayer player, BlockPos at, Direction face) {
		return TargetSightline.block(player.level(), CollisionContext.of(player), player.getEyePosition(), at, player.blockInteractionRange(), face);
	}

	@Override
	public void resumed(ServerPlayer player) {
		super.resumed(player);
		paused = felling != null;
	}

	@Override
	public void cancel(ServerPlayer player) {
		if (felling != null) felling.cancel(player);
		felling = null;
		super.cancel(player);
	}

	@Override
	TickResult finish(ServerPlayer player, long now) {
		if (felled == 0 && planted == 0) return TickResult.failed("NO_TREES", "No grown " + (species == null ? "tree" : species)
				+ " to fell and no sapling to plant within " + radius + " blocks of " + cell(center) + leftAlone(), 0.0D);
		String text = facts(player) + String.format(Locale.ROOT, " in %.0f s; %d sapling(s) growing here", seconds(now), saplings.size()) + leftAlone();
		if (felled == 0 && !treeSeen) text += "; no grown tree seen here to fell";
		// Trees that stand here but were not felled are not made up for by saplings planted beside them.
		return asked > felled && (felled > 0 || treeSeen || planted < asked)
				? TickResult.failed("NO_TREES", "Felled " + felled + " of " + asked + "; " + text, progress())
				: TickResult.succeeded("FARM_TENDED", text);
	}

	@Override
	String facts(ServerPlayer player) {
		List<String> rows = new ArrayList<>();
		if (felled > 0) rows.add("felled " + felled + " tree(s)");
		if (planted > 0) rows.add("planted " + planted + " sapling(s)");
		return String.join(", ", rows);
	}

	@Override
	double progress() {
		return Math.min(0.99D, (felled + planted) / (2.0D * (asked > 0 ? asked : DEFAULT_TREES)));
	}
}
