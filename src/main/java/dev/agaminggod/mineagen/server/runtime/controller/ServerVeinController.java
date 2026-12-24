package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import dev.agaminggod.mineagen.server.perception.ThreatPerception;
import dev.agaminggod.mineagen.server.runtime.InventoryRoom;
import dev.agaminggod.mineagen.server.runtime.TargetSightline;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputStates;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

/**
 * mine_vein: fells the tree or mines the ore vein a seen block belongs to, each block an ordinary break_block chosen from
 * what the body perceives ({@link VeinPlan}). It never breaks what the body stands on, and stops on lava, damage, a
 * sensed hostile, a full inventory, maxBlocks or the timeout. A tree whose seen logs it cannot all reach is refused
 * before the first swing, so it never leaves floating logs. With {@link #collectsDrops} a vein picks up its own drops.
 */
public final class ServerVeinController implements ServerController {
	public interface Environment {
		/** Admits one break_block and holds its final tool (throws its refusal); swinging starts on its first tick. */
		ServerController breakBlock(ServerPlayer body, BlockPos at, long timeoutMs);
	}

	static final double HOSTILE_RANGE = ThreatPerception.VEIN_MOB_RANGE;
	static final long BLOCK_TIMEOUT_MS = 15_000L;
	static final int ENTER_TICKS = 40;
	/** One eased half-turn plus two ticks for the view to settle. No walking or digging during the check. */
	static final int LOOK_TICKS = 8;
	/** Stances a vein may step to for blocks under the body; each needs a new block broken since the last. */
	static final int STEP_OFFS = 3;
	/** Ticks the head rests on the last opened face: an unseen cell is re-tested only once a second ({@link SeenTerrain}). */
	static final int RELOOK_TICKS = 24;

	/** The most a vein spends walking to its own drops after the last block. */
	static final long COLLECT_MS = 8_000L;

	private enum Phase { PLAN, APPROACH, OPEN_COLUMN, ENTER, CUT, RELOOK, COLLECT }

	private final BlockPos target;
	private final int maxBlocks;
	private final long deadline;
	private final long startedAt;
	private final Environment environment;
	private final CombatInputLease input = new CombatInputLease();
	private boolean topTaken;

	private Phase phase = Phase.PLAN;
	private String family;
	private VeinPlan.Kind kind;
	private String blockName;
	private BlockPos base, stance;
	private boolean column;
	private int enterTicks, lookTicks;
	private float lastHealth = Float.NaN;
	private final java.util.Map<java.util.UUID, double[]> hostileDistances = new java.util.HashMap<>();
	private ServerNavigationController approach;
	private ServerController breaking;
	private BlockPos breakingAt;
	private boolean breakingLeaves;
	private final List<BlockPos> broken = new ArrayList<>();
	private final Set<BlockPos> skipped = new HashSet<>();
	private final java.util.Map<BlockPos, String> skipWhy = new java.util.LinkedHashMap<>();
	private int leaves, planned = 1;
	private int stepOffs, relookedAt = -1, relookTicks;
	/** Stances already tried: a refused walk gives the next candidate its turn. */
	private final Set<BlockPos> triedStances = new HashSet<>();
	private boolean underOnly;
	/** Who may take a drop; null leaves a vein's drops where they fell. */
	private java.util.function.BiPredicate<ServerPlayer, net.minecraft.world.entity.Entity> mayTake;
	private java.util.function.Predicate<ServerPlayer> mayDrop;
	private Set<String> keep = Set.of();
	/** Junk stacks thrown for room this call. */
	private final java.util.List<String> thrownForRoom = new java.util.ArrayList<>();
	/** Items near the block before its break, so only what the break let fall counts as its drop. */
	private Set<java.util.UUID> itemsBefore = Set.of();
	private final LinkedHashSet<java.util.UUID> drops = new LinkedHashSet<>();
	private KillDropCollector collector;
	/** The VEIN_MINED text, fixed at the last block while the drops are collected. */
	private String minedText;

	public ServerVeinController(BlockPos target, int maxBlocks, long timeoutMs, long now, Environment environment) {
		if (maxBlocks < 1 || maxBlocks > VeinPlan.MAX_BLOCKS) throw new IllegalArgumentException("maxBlocks must be 1.." + VeinPlan.MAX_BLOCKS);
		if (timeoutMs <= 0L) throw new IllegalArgumentException("timeoutMs must be positive");
		this.target = target.immutable();
		this.maxBlocks = maxBlocks;
		this.startedAt = now;
		this.deadline = now + timeoutMs;
		this.environment = environment;
	}

	/** Picks up the vein's own drops before reporting; {@code mayTake} is the protection policy's pickup rule. */
	public ServerVeinController collectsDrops(java.util.function.BiPredicate<ServerPlayer, net.minecraft.world.entity.Entity> mayTake) {
		this.mayTake = mayTake;
		return this;
	}

	/** A full bag throws junk for a block's drop instead of ending the vein; {@code mayDrop} is the protection policy's rule. */
	public ServerVeinController makingRoom(java.util.function.Predicate<ServerPlayer> mayDrop, Set<String> keep) {
		this.mayDrop = mayDrop;
		this.keep = keep;
		return this;
	}

	@Override
	public TickResult tick(ServerPlayer player, long now) {
		if (!player.isAlive()) return stop(player, "AGENT_DEAD", "Agent player died", false, now);
		if (Float.isNaN(lastHealth)) lastHealth = player.getHealth();
		if (now >= deadline) return stop(player, "VEIN_TIMEOUT", "timeoutMs ran out", true, now);
		TickResult danger = danger(player, now);
		if (danger != null) return danger;
		if (breaking != null) return breakTick(player, now);
		return switch (phase) {
			case PLAN -> plan(player, now);
			case APPROACH -> approachTick(player, now);
			case OPEN_COLUMN -> openColumn(player, now);
			case ENTER -> enter(player, now);
			case CUT -> cut(player, now);
			case RELOOK -> relook(player, now);
			case COLLECT -> collect(player, now);
		};
	}

	@Override
	public void cancel(ServerPlayer player) {
		if (approach != null) approach.cancel(player);
		if (breaking != null) breaking.cancel(player);
		if (collector != null) collector.cancel(player);
		approach = null;
		breaking = null;
		collector = null;
		input.release();
	}


	/** A tree whose top is out of reach is cut all the same: the caller takes the rest down (farm's tree job). */
	void leavesTop() {
		topTaken = true;
	}

	/** The logs cut so far (farm's tree job). */
	List<BlockPos> cutSoFar() {
		return List.copyOf(broken);
	}

	/** Something else held the body for a while: health is read afresh and the block in hand begun again (farm's tree job). */
	void pausedBefore(ServerPlayer player) {
		lastHealth = Float.NaN;
		input.release();
		if (breaking != null) breaking.cancel(player);
		breaking = null;
		breakingAt = null;
		if (approach != null) approach.resumed(player);
		enterTicks = 0;
	}

	/** A retreat can leave the named block behind the player after its sight memory expires. */
	static AgentInputState turnToTarget(Vec3 eye, BlockPos target, double range, float yaw, float pitch, int slot, int ticks) {
		if (ticks >= LOOK_TICKS || !VeinPlan.reachable(eye, target, range)) return null;
		Vec3 delta = Vec3.atCenterOf(target).subtract(eye);
		float heading = delta.horizontalDistanceSqr() < 1.0E-8D ? yaw : (float) Math.toDegrees(Math.atan2(-delta.x, delta.z));
		float vertical = (float) -Math.toDegrees(Math.atan2(delta.y, delta.horizontalDistance()));
		return AgentInputState.idle(AgentInputStates.turnYaw(yaw, heading), AgentInputStates.turnPitch(pitch, vertical), slot);
	}

	private TickResult plan(ServerPlayer player, long now) {
		SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
		// A coordinate is permission to look, never proof of ore. After turning require fresh sight, even
		// when the view on the previous tick was cached. All ordinary break and danger checks still apply.
		int x = target.getX(), y = target.getY(), z = target.getZ();
		BlockState state = lookTicks == 0 || seen.eyeSeesNow(x, y, z) ? seen.known(x, y, z) : null;
		if (state == null) {
			AgentInputState look = turnToTarget(player.getEyePosition(), target, player.blockInteractionRange(),
					player.getYRot(), player.getXRot(), player.getInventory().getSelectedSlot(), lookTicks);
			if (look != null) {
				lookTicks++;
				float pitch = EndermanGaze.clearStepPitch(player, look.yaw(), look.pitch());
				input.apply(player, AgentInputState.idle(look.yaw(), pitch, look.selectedSlot()));
				return TickResult.running(progress());
			}
		}
		input.release();
		family = VeinPlan.family(state == null ? null : blockId(state));
		kind = VeinPlan.kind(family);
		if (kind == null) return fail(player, "INVALID_VEIN_TARGET", (state == null
				? "The block at " + cell(target) + " is not in view from here (an ore seen earlier may now be behind rock); dig or walk until it shows"
				: blockId(state) + " at " + cell(target) + " is not a log, stem or ore") + "; mine_vein fells a tree or mines an ore vein it sees", now);
		blockName = blockId(state);
		if (kind == VeinPlan.Kind.VEIN) {
			planned = Math.min(maxBlocks, component(player).size());
			phase = Phase.CUT;
			return cut(player, now);
		}
		List<BlockPos> logs = VeinPlan.component(List.of(target), family, at -> known(player, at), maxBlocks + 1);
		if (logs.size() > maxBlocks) return fail(player, "TREE_TOO_BIG", "More than maxBlocks " + maxBlocks + " seen logs belong to this tree;"
				+ " felling part of it would leave floating logs. Not swung; raise maxBlocks (up to " + VeinPlan.MAX_BLOCKS + ") or mine logs one by one", now);
		planned = logs.size();
		base = VeinPlan.trunkBase(logs, player.position());
		BlockPos feet = player.blockPosition();
		boolean beside = feet.getY() == base.getY() && Math.abs(feet.getX() - base.getX()) + Math.abs(feet.getZ() - base.getZ()) == 1
				&& player.onGround();
		stance = beside ? feet : VeinPlan.stance(base, player.position(), at -> open(player, at), at -> floor(player, at));
		if (stance == null) return fail(player, "NO_STANCE", "No seen standing cell beside the trunk base " + cell(base)
				+ " (open feet and head over a solid floor); stand beside the trunk first", now);
		column = floor(player, base.below());
		double range = player.blockInteractionRange();
		List<BlockPos> out = column ? VeinPlan.outOfReach(logs, range, VeinPlan.eyeAt(stance), VeinPlan.columnEye(base))
				: VeinPlan.outOfReach(logs, range, VeinPlan.eyeAt(stance));
		if (!out.isEmpty() && !topTaken) {
			BlockPos high = out.stream().max(java.util.Comparator.comparingInt(BlockPos::getY)).orElseThrow();
			return fail(player, "TREE_OUT_OF_REACH", out.size() + " of " + logs.size() + " seen logs are out of reach from the trunk (highest at "
					+ cell(high) + "); felling would leave them floating. Not swung; pillar up beside the trunk or mine the reachable logs one by one", now);
		}
		phase = feet.equals(stance) ? Phase.OPEN_COLUMN : Phase.APPROACH;
		return TickResult.running(progress());
	}

	private TickResult approachTick(ServerPlayer player, long now) {
		input.release();
		if (approach == null) approach = new ServerNavigationController(Vec3.atBottomCenterOf(stance), 0.35D, false, now, Math.max(1L, deadline - now), false);
		TickResult result = approach.tick(player, now);
		if (result.state() == State.RUNNING) return TickResult.running(progress());
		approach.cancel(player);
		approach = null;
		if (kind == VeinPlan.Kind.VEIN) {
			// A step off the ore: whatever happened, cut what is in reach from where the body is now.
			skipped.removeIf(at -> "under the body".equals(skipWhy.get(at)));
			skipWhy.values().removeIf("under the body"::equals);
			phase = Phase.CUT;
			return TickResult.running(progress());
		}
		if (result.state() != State.SUCCEEDED) return fail(player, result.reasonCode(), "Could not reach the standing cell " + cell(stance)
				+ " beside the trunk: " + result.message(), now);
		phase = Phase.OPEN_COLUMN;
		return TickResult.running(progress());
	}

	/** The trunk's two lowest cells, head height first, so the body can step into the column. */
	private TickResult openColumn(ServerPlayer player, long now) {
		if (!column) {
			phase = Phase.CUT;
			return TickResult.running(progress());
		}
		for (BlockPos cell : List.of(base.above(), base)) {
			BlockState state = SeenTerrain.of(player).known(cell.getX(), cell.getY(), cell.getZ());
			if (state == null || open(player, cell)) continue;
			String id = blockId(state);
			if (skipped.contains(cell) || !family.equals(VeinPlan.family(id)) && !VeinPlan.leaves(id)) {
				// Something else stands in the column (a vine, a block): cut from beside the trunk only.
				column = false;
				phase = Phase.CUT;
				return TickResult.running(progress());
			}
			return startBreak(player, cell, VeinPlan.leaves(id), now);
		}
		phase = Phase.ENTER;
		enterTicks = 0;
		return enter(player, now);
	}

	/** One step into the opened column, onto the floor the trunk stood on. */
	private TickResult enter(ServerPlayer player, long now) {
		double dx = base.getX() + 0.5D - player.getX(), dz = base.getZ() + 0.5D - player.getZ();
		if (player.blockPosition().equals(base) && player.onGround() && Math.abs(dx) <= 0.2D && Math.abs(dz) <= 0.2D) {
			input.release();
			phase = Phase.CUT;
			return TickResult.running(progress());
		}
		if (++enterTicks > ENTER_TICKS) {
			input.release();
			// Could not step in: what is in reach from here is still cut.
			column = false;
			phase = Phase.CUT;
			return TickResult.running(progress());
		}
		float[] keys = BrinkGuard.keysToward(player.getYRot(), dx, dz);
		input.apply(player, new AgentInputState(keys[0], keys[1], false, false, false, false, false,
				player.getYRot(), player.getXRot(), player.getInventory().getSelectedSlot(), InteractionHand.MAIN_HAND));
		return TickResult.running(progress());
	}


	private TickResult cut(ServerPlayer player, long now) {
		input.release();
		if (broken.size() >= maxBlocks) return done(player, "maxBlocks " + maxBlocks + " reached", now);
		Vec3 eye = player.getEyePosition();
		double range = player.blockInteractionRange();
		List<BlockPos> candidates = new ArrayList<>();
		for (BlockPos at : component(player)) {
			if (skipped.contains(at) || broken.contains(at)) continue;
			if (VeinPlan.underBody(player.getBoundingBox(), at)) { skip(at, "under the body"); continue; }
			if (VeinPlan.reachable(eye, at, range)) candidates.add(at);
		}
		candidates.sort(VeinPlan.order(kind, eye));
		for (BlockPos at : candidates) {
			Vec3 aim = TargetSightline.block(player.level(), CollisionContext.of(player), eye, at, range, null);
			if (aim != null) return startBreak(player, at, false, now);
			// Hidden: a player cuts the leaves in front of a branch log.
			BlockPos leaf = kind == VeinPlan.Kind.TREE && leaves < VeinPlan.MAX_LEAVES ? leavesInTheWay(player, eye, at) : null;
			if (leaf != null && !skipped.contains(leaf)) return startBreak(player, leaf, true, now);
			skip(at, "not in sight");
		}
		return noneInReach(player, now);
	}

	/**
	 * Nothing left in reach and sight. A vein first looks once at the face it opened, then steps off onto a seen cell
	 * beside to mine blocks under the body, as a player does with an ore in the floor.
	 */
	private TickResult noneInReach(ServerPlayer player, long now) {
		if (kind != VeinPlan.Kind.VEIN) return done(player, null, now);
		if (!broken.isEmpty() && relookedAt != broken.size() && broken.size() < maxBlocks) {
			relookedAt = broken.size();
			relookTicks = 0;
			phase = Phase.RELOOK;
			return TickResult.running(progress());
		}
		List<BlockPos> under = new ArrayList<>();
		for (BlockPos at : component(player)) if (!broken.contains(at) && "under the body".equals(skipWhy.get(at))) under.add(at);
		if (!under.isEmpty() && stepOffs < STEP_OFFS && broken.size() < maxBlocks) {
			BlockPos to = VeinPlan.stepOff(player.blockPosition(), player.position(), under, at -> open(player, at), at -> floor(player, at),
					player.blockInteractionRange(), triedStances);
			if (to != null) {
				stepOffs++;
				triedStances.add(to.immutable());
				stance = to;
				phase = Phase.APPROACH;
				return TickResult.running(progress());
			}
		}
		underOnly = broken.isEmpty() && !under.isEmpty();
		return done(player, null, now);
	}

	/** The head rests on the last opened face so the cells it uncovered are seen before deciding. */
	private TickResult relook(ServerPlayer player, long now) {
		BlockPos last = broken.get(broken.size() - 1);
		Vec3 eye = player.getEyePosition();
		double dx = last.getX() + 0.5D - eye.x, dy = last.getY() + 0.5D - eye.y, dz = last.getZ() + 0.5D - eye.z;
		float yaw = (float) (Math.toDegrees(Math.atan2(-dx, dz)));
		float pitch = (float) (-Math.toDegrees(Math.atan2(dy, Math.sqrt(dx * dx + dz * dz))));
		input.apply(player, new AgentInputState(0.0F, 0.0F, false, false, false, false, false,
				yaw, pitch, player.getInventory().getSelectedSlot(), InteractionHand.MAIN_HAND));
		if (++relookTicks < RELOOK_TICKS) return TickResult.running(progress());
		input.release();
		// Blocks skipped as unseen before may show now.
		skipped.removeIf(at -> "not in sight".equals(skipWhy.get(at)));
		skipWhy.values().removeIf("not in sight"::equals);
		phase = Phase.CUT;
		return TickResult.running(progress());
	}

	private TickResult startBreak(ServerPlayer player, BlockPos at, boolean leaf, long now) {
		if (!leaf) {
			TickResult guarded = piglinGuard(player, at, now);
			if (guarded != null) return guarded;
		}
		itemsBefore = leaf || mayTake == null ? Set.of() : itemIds(itemsNear(player, at));
		try {
			breaking = environment.breakBlock(player, at, Math.max(1L, Math.min(BLOCK_TIMEOUT_MS, deadline - now)));
		} catch (AgentDomainException refused) {
			switch (refused.code()) {
				case "TARGET_NOT_VISIBLE", "UNSEEN_BELOW", "TARGET_CHANGED" -> {
					skip(at, refused.code().equals("UNSEEN_BELOW") ? "the drop under it is unseen" : "not in sight");
					return TickResult.running(progress());
				}
				case "LAVA_BEHIND" -> {
					return stop(player, "LAVA_AHEAD", refused.getMessage(), false, now);
				}
				default -> {
					return stop(player, refused.code(), refused.getMessage(), false, now);
				}
			}
		}
		// Admission holds the tool the sub-action will swing, including any main-inventory swap.
		if (!leaf) {
			TickResult room = inventoryRoom(player, at, player.level().getBlockState(at), now);
			if (room != null) return room;
		}
		breakingAt = at;
		breakingLeaves = leaf;
		return breakTick(player, now);
	}

	/**
	 * Vanilla (PiglinAi.angerNearbyPiglins): breaking a guarded_by_piglins block angers every idle piglin whose box touches
	 * the player's box grown by 16 on each axis, seen or not, so a piglin 17 blocks away diagonally is inside it.
	 */
	public static final double PIGLIN_GUARD_RANGE = 16.0D;

	public static boolean angersPiglins(boolean guardedBlock, net.minecraft.world.phys.AABB body, net.minecraft.world.phys.AABB piglin) {
		return guardedBlock && body.inflate(PIGLIN_GUARD_RANGE).intersects(piglin);
	}

	/** A stop naming a calm piglin, seen or heard, that breaking this gold would turn on the body; null when none. */
	private TickResult piglinGuard(ServerPlayer player, BlockPos at, long now) {
		BlockState state = player.level().getBlockState(at);
		if (!state.is(BlockTags.GUARDED_BY_PIGLINS)) return null;
		net.minecraft.world.phys.AABB body = player.getBoundingBox();
		for (var piglin : player.level().getEntitiesOfClass(net.minecraft.world.entity.monster.piglin.Piglin.class, body.inflate(PIGLIN_GUARD_RANGE + 1.0D),
				// Vanilla angers only idle piglins (PiglinAi.isIdle): one fleeing, fighting or admiring is left out.
				p -> p.isAlive() && p.getTarget() != player && p.getBrain().isActive(net.minecraft.world.entity.schedule.Activity.IDLE))) {
			if (!angersPiglins(true, body, piglin.getBoundingBox())) continue;
			return stop(player, "PIGLINS_NEAR_GOLD", String.format(Locale.ROOT,
					"a calm piglin is %.1f blocks away (seen or heard): breaking %s with a piglin within %d blocks on each axis turns them on you (vanilla), gold armour or not; mine it once they are further off",
					player.distanceTo(piglin), blockId(state), (int) PIGLIN_GUARD_RANGE), false, now);
		}
		return null;
	}

	private TickResult breakTick(ServerPlayer player, long now) {
		if (!breakingLeaves && breakingAt != null) {
			TickResult guarded = piglinGuard(player, breakingAt, now);
			if (guarded != null) return guarded;
		}
		TickResult result = breaking.tick(player, now);
		if (result.state() == State.RUNNING) return TickResult.running(progress());
		BlockPos at = breakingAt;
		boolean leaf = breakingLeaves;
		breaking = null;
		breakingAt = null;
		if (result.state() == State.SUCCEEDED) {
			if (leaf) leaves++;
			else {
				broken.add(at);
				if (mayTake != null) witnessDrops(player, at);
			}
			String lava = lavaBeside(player, at);
			if (lava != null) return stop(player, "LAVA_OPENED", "Lava " + lava + " beside the opening at " + cell(at), false, now);
			return TickResult.running(progress());
		}
		switch (result.reasonCode()) {
			case "TARGET_NOT_VISIBLE", "AIM_NOT_REACHED", "TARGET_CHANGED", "TARGET_NOT_STARTED" -> {
				skip(at, "not in sight");
				return TickResult.running(progress());
			}
			default -> {
				return stop(player, result.reasonCode(), result.message(), false, now);
			}
		}
	}

	/** The first leaves block on the sight line to a hidden log, when leaves are all that hide it. */
	private static BlockPos leavesInTheWay(ServerPlayer player, Vec3 eye, BlockPos log) {
		BlockHitResult hit = player.level().clip(new ClipContext(eye, Vec3.atCenterOf(log), ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
		if (hit.getType() != HitResult.Type.BLOCK || hit.getBlockPos().equals(log)) return null;
		BlockState state = player.level().getBlockState(hit.getBlockPos());
		if (!VeinPlan.leaves(blockId(state))) return null;
		return VeinPlan.reachable(eye, hit.getBlockPos(), player.blockInteractionRange()) ? hit.getBlockPos().immutable() : null;
	}

	private List<BlockPos> component(ServerPlayer player) {
		List<BlockPos> seeds = new ArrayList<>(broken);
		if (!seeds.contains(target)) seeds.add(0, target);
		return VeinPlan.component(seeds, family, at -> known(player, at), VeinPlan.SEARCH_LIMIT);
	}


	private TickResult danger(ServerPlayer player, long now) {
		float health = player.getHealth();
		if (health < lastHealth - 0.01F) {
			String source = player.getLastDamageSource() == null ? "unknown" : player.getLastDamageSource().getMsgId();
			return stop(player, "DAMAGE_TAKEN", "Took " + fmt(lastHealth - health) + " damage (" + source + "); health " + fmt(health), false, now);
		}
		lastHealth = health;
		if (player.tickCount % 5 == 0) {
			Mob nearest = null;
			for (Mob mob : player.level().getEntitiesOfClass(Mob.class, player.getBoundingBox().inflate(HOSTILE_RANGE),
					mob -> player.distanceTo(mob) <= HOSTILE_RANGE && ThreatPerception.isSensedThreat(player, mob)
							&& ServerDigController.stopsDig(player, mob, hostileDistances, true))) {
				if (nearest == null || player.distanceTo(mob) < player.distanceTo(nearest)) nearest = mob;
			}
			if (nearest != null) return stop(player, "HOSTILE_NEAR", BuiltInRegistries.ENTITY_TYPE.getKey(nearest.getType()) + " " + nearest.getUUID()
					+ " at " + cell(nearest.blockPosition()) + ", " + fmt(player.distanceTo(nearest)) + " blocks away", false, now);
		}
		return null;
	}

	private TickResult inventoryRoom(ServerPlayer player, BlockPos at, BlockState state, long now) {
		if (player.isCreative() || player.getInventory().getFreeSlot() >= 0) return null;
		for (ItemStack drop : Block.getDrops(state, player.level(), at, null, player, player.getMainHandItem())) {
			if (InventoryRoom.canTake(player, drop)) continue;
			boolean mayThrow = mayDrop != null && mayDrop.test(player);
			// The walk to the drops throws the junk once it stands at one; thrown here, it is back in the bag before the walk starts.
			if (mayThrow && kind == VeinPlan.Kind.VEIN && mayTake != null && KillDropCollector.hasJunkFor(player, drop, keep)) continue;
			if (mayThrow) thrownForRoom.addAll(KillDropCollector.throwJunk(player, drop, KillDropCollector.ROOM_STACKS - thrownForRoom.size(),
					KillDropCollector.junkBut(BuiltInRegistries.ITEM.getKey(drop.getItem()).toString(), keep), true, dev.agaminggod.mineagen.server.runtime.ItemDropLedger.Cause.DIG));
			if (!InventoryRoom.canTake(player, drop)) return stop(player, "INVENTORY_FULL", "Inventory is full; "
					+ BuiltInRegistries.ITEM.getKey(drop.getItem()) + " from " + blockId(state) + " at " + cell(at) + " would stay on the ground", false, now);
		}
		return null;
	}

	private static String lavaBeside(ServerPlayer player, BlockPos opened) {
		SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
		for (Direction side : Direction.values()) {
			BlockPos next = opened.relative(side);
			BlockState state = seen.known(next.getX(), next.getY(), next.getZ());
			if (state != null && state.getFluidState().is(FluidTags.LAVA)) return "seen at " + cell(next);
		}
		return null;
	}


	private TickResult done(ServerPlayer player, String why, long now) {
		cancel(player);
		if (broken.isEmpty() && underOnly) return TickResult.failed("VEIN_UNDER_BODY", "Every seen block of the vein at " + cell(target)
				+ " in reach lies under the body and no seen standing cell beside it reaches one; step off it and call again" + left(player), 0.0D);
		if (broken.isEmpty()) return TickResult.failed("NOTHING_MINED", "No block of the " + noun() + " at " + cell(target)
				+ " was in reach and sight" + left(player), 0.0D);
		String text = facts(now) + (why == null ? "" : "; " + why) + left(player);
		if (kind == VeinPlan.Kind.VEIN && mayTake != null && anyAlive(player, drops) && deadline - now > 1_000L) {
			minedText = text;
			collector = new KillDropCollector(drops, mayTake, now, Math.min(COLLECT_MS, deadline - now - 500L)).refusingLavaGaps().makingRoom(mayDrop).ownBreaks(keep);
			phase = Phase.COLLECT;
			return TickResult.running(progress());
		}
		return TickResult.succeeded(kind == VeinPlan.Kind.TREE ? "TREE_FELLED" : "VEIN_MINED", text);
	}

	/** Walks to each drop the vein let fall, then reports what came in and what was left. */
	private TickResult collect(ServerPlayer player, long now) {
		String summary = collector.tick(player, now);
		if (summary == null) return TickResult.running(progress());
		collector.cancel(player);
		collector = null;
		input.release();
		return TickResult.succeeded("VEIN_MINED", minedText + "; drops: " + summary);
	}

	/**
	 * Remembers the drops the body saw fall, so the walk to them knows where to go once the pocket's rim hides them; a drop
	 * it did not see is never walked to.
	 */
	private void witnessDrops(ServerPlayer player, BlockPos at) {
		for (net.minecraft.world.entity.item.ItemEntity item : itemsNear(player, at)) {
			if (itemsBefore.contains(item.getUUID()) || !dev.agaminggod.mineagen.server.perception.ObservationVisibility.canSeeEntity(player, item)) continue;
			dev.agaminggod.mineagen.server.perception.ObservedDrops.remember(player, item, dev.agaminggod.mineagen.server.perception.ObservedDrops.Source.BREAK);
			drops.add(item.getUUID());
		}
		itemsBefore = Set.of();
	}

	private static List<net.minecraft.world.entity.item.ItemEntity> itemsNear(ServerPlayer player, BlockPos at) {
		return player.level().getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class, new net.minecraft.world.phys.AABB(at).inflate(1.0D),
				item -> item.isAlive() && !item.getItem().isEmpty());
	}

	static Set<java.util.UUID> itemIds(List<net.minecraft.world.entity.item.ItemEntity> items) {
		Set<java.util.UUID> ids = new HashSet<>();
		for (var item : items) ids.add(item.getUUID());
		return ids;
	}

	private static boolean anyAlive(ServerPlayer player, java.util.Collection<java.util.UUID> ids) {
		var level = (net.minecraft.server.level.ServerLevel) player.level();
		for (java.util.UUID id : ids) if (level.getEntity(id) instanceof net.minecraft.world.entity.item.ItemEntity item && item.isAlive()) return true;
		return false;
	}

	private TickResult stop(ServerPlayer player, String code, String why, boolean timedOut, long now) {
		cancel(player);
		String message = why + (broken.isEmpty() && leaves == 0 ? madeRoom() : "; so far " + facts(now)) + (kind == null ? "" : left(player));
		return timedOut ? TickResult.timedOut(code, message, progress()) : TickResult.failed(code, message, progress());
	}

	private TickResult fail(ServerPlayer player, String code, String why, long now) {
		cancel(player);
		return TickResult.failed(code, why, 0.0D);
	}

	private String facts(long now) {
		return String.format(Locale.ROOT, "%s %d %s in %.1f s%s", kind == VeinPlan.Kind.TREE ? "felled:" : "mined:", broken.size(),
				blockName, (now - startedAt) / 1000.0D, leaves == 0 ? "" : ", cleared " + leaves + " leaves")
				+ madeRoom();
	}

	private String madeRoom() {
		return thrownForRoom.isEmpty() ? "" : "; made room: dropped " + String.join(", ", thrownForRoom);
	}

	/** Seen blocks of the tree or vein still standing, and why each was left. */
	private String left(ServerPlayer player) {
		if (family == null) return "";
		LinkedHashSet<String> rows = new LinkedHashSet<>();
		int count = 0;
		for (BlockPos at : component(player)) {
			if (broken.contains(at)) continue;
			count++;
			if (rows.size() < 4) rows.add(cell(at) + " (" + skipWhy.getOrDefault(at, "out of reach") + ")");
		}
		if (count == 0) return kind == VeinPlan.Kind.TREE ? "; no seen log of it is left" : "; no seen block of it is left";
		return "; " + count + " seen " + (kind == VeinPlan.Kind.TREE ? "log(s)" : "block(s)") + " left: " + String.join(", ", rows)
				+ (count > rows.size() ? ", ..." : "");
	}

	private void skip(BlockPos at, String why) {
		skipped.add(at);
		skipWhy.putIfAbsent(at, why);
	}

	private String noun() {
		return kind == VeinPlan.Kind.TREE ? "tree" : "vein";
	}

	private double progress() {
		return Math.min(1.0D, broken.size() / (double) Math.max(1, planned));
	}

	private static String known(ServerPlayer player, BlockPos at) {
		BlockState state = SeenTerrain.of(player).known(at.getX(), at.getY(), at.getZ());
		return state == null ? null : blockId(state);
	}

	private static boolean open(ServerPlayer player, BlockPos at) {
		BlockState state = SeenTerrain.of(player).known(at.getX(), at.getY(), at.getZ());
		return state != null && state.getCollisionShape(player.level(), at).isEmpty() && state.getFluidState().isEmpty();
	}

	private static boolean floor(ServerPlayer player, BlockPos at) {
		BlockState state = SeenTerrain.of(player).known(at.getX(), at.getY(), at.getZ());
		return state != null && state.getFluidState().isEmpty() && state.isFaceSturdy(player.level(), at, Direction.UP)
				&& VeinPlan.family(blockId(state)) == null;
	}

	private static String blockId(BlockState state) {
		return BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
	}

	private static String cell(BlockPos at) {
		return at.getX() + "," + at.getY() + "," + at.getZ();
	}

	private static String fmt(double value) {
		return String.format(Locale.ROOT, "%.1f", value);
	}
}
