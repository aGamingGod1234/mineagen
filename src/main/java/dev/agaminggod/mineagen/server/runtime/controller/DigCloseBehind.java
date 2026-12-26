package dev.agaminggod.mineagen.server.runtime.controller;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import dev.agaminggod.mineagen.server.WorldMemory;
import dev.agaminggod.mineagen.server.runtime.AdvancedInteractionService;
import dev.agaminggod.mineagen.server.runtime.HotbarSwapTarget;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

/**
 * Lava that got into a dig's own way down runs after it, a stair faster than a pickaxe opens the next one. A player who
 * hears it back there turns round, closes the way behind with a block or two and digs on; so does this.
 */
public final class DigCloseBehind {
	/** Every lava sound still remembered counts: it is its place in the cut that matters, not how far off it is. */
	static final double HEARD = 32.0D;
	/** Times a way behind that could not be closed is tried again, one step further on each time. */
	static final int MAX_FAILURES = 3;

	/** How near its last dig's end a body must start for that dig's cut to lead to it. */
	static final int SAME_PLACE = 2;

	/** The last dig of each body: an order that goes on from its end has that cut behind it too. */
	private static final Map<ServerPlayer, Last> LAST = WorldMemory.perBody();

	private record Last(BlockPos feet, Object level, DigCloseBehind behind, Set<BlockPos> cut, long at) { }

	/** The cut of the orders before this one, when it began where the last of them ended. */
	private final Set<BlockPos> before = new HashSet<>();
	/** Cells of the cut that lie behind a wall already put up. */
	private final Set<BlockPos> closedOff = new HashSet<>();
	/** The blocks put up against that lava, by this order and those it goes on from: the next dig leaves them in. */
	private final Set<BlockPos> walls = new HashSet<>();
	private final Deque<BlockPos> toClose = new ArrayDeque<>();
	private final List<BlockPos> closed = new ArrayList<>();
	private boolean running;
	private boolean failed;
	private int failures;

	/** Off unless -Dmineagen.dig.closeBehind=true. */
	static boolean enabled() {
		return dev.agaminggod.mineagen.server.Switches.get("dig.closeBehind");
	}

	/** The first step of an order: takes over what the dig that ended here knew, and is this body's last dig from now on. */
	void begins(ServerPlayer player, BlockPos feet, Set<BlockPos> cut) {
		Last last = LAST.get(player);
		if (last != null && last.behind != this && last.level == player.level() && last.feet.distManhattan(feet) <= SAME_PLACE) {
			takesOver(last.behind, last.cut);
			walls.removeIf(at -> player.level().getBlockState(at).canBeReplaced());
			// A chain of digs stays as cheap to look at as one: what lies far up the way is left out.
			before.removeIf(at -> at.distManhattan(feet) > FAR_BACK);
			closedOff.retainAll(before);
		}
		at(player, feet, cut);
	}

	void takesOver(DigCloseBehind other, Set<BlockPos> cut) {
		before.addAll(other.before);
		before.addAll(cut);
		closedOff.addAll(other.closedOff);
		walls.addAll(other.walls);
	}

	Set<BlockPos> walls() {
		return walls;
	}

	/** Where this body's dig stands now, for the order after it. */
	void at(ServerPlayer player, BlockPos feet, Set<BlockPos> cut) {
		idleCut = null;
		LAST.put(player, new Last(feet.immutable(), player.level(), this, cut, player.level().getGameTime()));
	}

	/**
	 * Between two orders a body stands where its last dig ended, and lava can still come down that dig's cut. The open
	 * cells round the body to close then, highest first; empty when the body stands elsewhere or no lava is heard or seen there.
	 */
	public static List<BlockPos> whileIdle(ServerPlayer player) {
		Last last = enabled() ? LAST.get(player) : null;
		if (last == null || !player.onGround() || player.isInLava() || last.level != player.level() || last.behind.idleTries >= MAX_FAILURES
				|| player.level().getGameTime() < last.behind.idleAgain) return List.of();
		BlockPos feet = player.blockPosition();
		if (last.feet.distManhattan(feet) > SAME_PLACE) return List.of();
		if (last.behind.idleCheck == player.level().getGameTime() / IDLE_TICKS) return last.behind.idleWay;
		last.behind.idleCheck = player.level().getGameTime() / IDLE_TICKS;
		Set<BlockPos> cut = last.behind.idleCut(last.cut);
		var seen = dev.agaminggod.mineagen.server.perception.SeenTerrain.of(player);
		BlockPos lava = last.behind.lavaBehind(feet, cut, dev.agaminggod.mineagen.server.perception.HearingPerception.lavaHeardPoints(player, feet, HEARD),
				at -> { var known = seen.known(at.getX(), at.getY(), at.getZ()); return known != null && known.getFluidState().is(net.minecraft.tags.FluidTags.LAVA); });
		return last.behind.idleWay = lava == null ? List.of() : openRound(player, feet, cut).stream()
				.filter(at -> !player.getBoundingBox().intersects(new net.minecraft.world.phys.AABB(at))).toList();
	}

	private static List<BlockPos> openRound(ServerPlayer player, BlockPos feet, Set<BlockPos> cut) {
		return wayBehind(feet, List.of(), cut, at -> player.level().getBlockState(at).canBeReplaced());
	}

	/** The whole cut of a body that digs no more, put together once. */
	private Set<BlockPos> idleCut(Set<BlockPos> cut) {
		return idleCut == null ? idleCut = whole(cut) : idleCut;
	}

	/**
	 * Lava falling down a shaft makes hardly a sound: a body that waits at its foot looks up the way it came for a moment
	 * now and then, for the first two minutes. The view to hold this tick (yaw, pitch), the old one again at the end, or null.
	 */
	public static float[] glance(ServerPlayer player) {
		Last last = enabled() ? LAST.get(player) : null;
		if (last == null || !player.onGround() || player.isSleeping() || last.level != player.level()) return null;
		DigCloseBehind behind = last.behind;
		long now = player.level().getGameTime(), since = now - last.at, tick = Math.floorMod(since - GLANCE_FIRST, GLANCE_EVERY);
		if (behind.viewAt < now - 1) behind.view = null;
		behind.viewAt = now;
		BlockPos feet = player.blockPosition();
		if (since < GLANCE_FIRST || since > GLANCE_FOR || last.feet.distManhattan(feet) > SAME_PLACE) return behind.view = null;
		if (tick > GLANCE_TICKS) return behind.view = null;
		// What the raised view shows is judged while it is up, whatever tick the regular check falls on.
		if (tick == GLANCE_TICKS / 2 || tick == GLANCE_TICKS) behind.idleCheck = Long.MIN_VALUE;
		if (tick == GLANCE_TICKS) {
			float[] before = behind.view;
			behind.view = null;
			return before;
		}
		if (behind.view == null) {
			BlockPos up = upTheCut(feet, behind.idleCut(last.cut), behind.closedOff);
			if (up == null) return null;
			behind.view = new float[] { player.getYRot(), player.getXRot() };
			behind.up = up;
		}
		Vec3 to = Vec3.atCenterOf(behind.up).subtract(player.getEyePosition());
		double flat = Math.hypot(to.x, to.z);
		return new float[] { flat < 0.5D ? behind.view[0] : (float) Math.toDegrees(Math.atan2(-to.x, to.z)), (float) -Math.toDegrees(Math.atan2(to.y, flat)) };
	}

	/** An order came while the body looked up: the view it had before, for one tick, else null. */
	public static float[] lookBack(ServerPlayer player) {
		Last last = enabled() ? LAST.get(player) : null;
		if (last == null) return null;
		giveBack(player, last.behind);
		if (last.behind.view == null) return null;
		float[] before = last.behind.view;
		last.behind.view = null;
		return last.behind.viewAt < player.level().getGameTime() - 1 ? null : before;
	}

	/** The highest cell of the cut within sight's easy reach over the head, or null when no lava can come from above. */
	static BlockPos upTheCut(BlockPos feet, Set<BlockPos> cut, Set<BlockPos> closedOff) {
		BlockPos up = null;
		for (BlockPos at : cut) if (at.getY() > feet.getY() + 1 && !closedOff.contains(at) && at.distManhattan(feet) <= GLANCE_FAR
				&& (up == null || at.getY() > up.getY() || at.getY() == up.getY() && at.distManhattan(feet) < up.distManhattan(feet))) up = at;
		return up;
	}

	/** Ticks a body stands still before the first look, so the look is not in the way of what comes right after a dig. */
	private static final int GLANCE_FIRST = 20;
	private static final int GLANCE_EVERY = 50;
	private static final int GLANCE_TICKS = 6;
	private static final int GLANCE_FOR = 2400;
	private static final int GLANCE_FAR = 12;
	/** The view to go back to while the body looks up, or null. */
	private float[] view;
	private long viewAt = Long.MIN_VALUE;
	private BlockPos up;

	/** The idle body puts a block at {@code at}: if it is there when the next dig begins, that dig leaves it in. */
	public static void idleWalled(ServerPlayer player, BlockPos at) {
		Last last = LAST.get(player);
		if (last != null) last.behind.walls.add(at.immutable());
	}

	/** The idle body went round its open cells: with all of them closed that cut is not looked at again, else it is tried again a little later. */
	public static void idleDone(ServerPlayer player) {
		Last last = LAST.get(player);
		if (last == null) return;
		DigCloseBehind behind = last.behind;
		giveBack(player, behind);
		behind.idleWay = List.of();
		BlockPos feet = player.blockPosition();
		Set<BlockPos> cut = behind.idleCut(last.cut);
		if (last.level == player.level() && last.feet.distManhattan(feet) <= SAME_PLACE && openRound(player, feet, cut).isEmpty()) behind.closeOff(feet, cut);
		else {
			behind.idleTries++;
			behind.idleAgain = player.level().getGameTime() + IDLE_RETRY;
		}
	}

	private void closeOff(BlockPos feet, Set<BlockPos> cut) {
		closedOff.addAll(cut);
		closedOff.remove(feet);
		closedOff.remove(feet.above());
	}

	/** Brings a plain block from the backpack into the hand's reach when the hotbar has none: the reflex only places from there. */
	public static void blockToHotbar(ServerPlayer player) {
		var bag = player.getInventory();
		if (player.containerMenu != player.inventoryMenu) return;
		for (String id : ServerDigController.FILLERS) for (int slot = 9; slot < 36; slot++) {
			if (!net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(bag.getItem(slot).getItem()).toString().equals(id)) continue;
			int hotbar = HotbarSwapTarget.blocks(bag, -1);
			boolean back = HotbarSwapTarget.givesBack(HotbarSwapTarget.buildKind(bag.getItem(hotbar)), hotbar, bag.getSelectedSlot());
			Last last = LAST.get(player);
			if (AdvancedInteractionService.swapIntoHotbar(player, slot, hotbar) == null && back && last != null && last.behind.pushedOut == null)
				last.behind.pushedOut = new int[] { slot, hotbar };
			return;
		}
	}

	/** The tool or food those blocks pushed out of the hotbar goes back to its place. */
	private static void giveBack(ServerPlayer player, DigCloseBehind behind) {
		if (behind.pushedOut == null || player.containerMenu != player.inventoryMenu) return;
		int slot = behind.pushedOut[0], hotbar = behind.pushedOut[1];
		behind.pushedOut = null;
		var now = player.getInventory().getItem(hotbar);
		if (now.isEmpty() || ServerDigController.FILLERS.contains(net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(now.getItem()).toString()))
			AdvancedInteractionService.swapIntoHotbar(player, slot, hotbar);
	}

	/** The backpack slot and hotbar slot of what a block pushed out, until it is given back. */
	private int[] pushedOut;

	/** Ticks between two looks of an idle body. */
	private static final int IDLE_TICKS = 10;
	/** Ticks before an idle body tries again to close what it could not. */
	private static final int IDLE_RETRY = 40;
	/** Cells of older digs further than this from the feet are forgotten. */
	private static final int FAR_BACK = 48;
	private int idleTries;
	private long idleAgain = Long.MIN_VALUE;
	private Set<BlockPos> idleCut;
	private long idleCheck = Long.MIN_VALUE;
	private List<BlockPos> idleWay = List.of();

	/** Everything dug on the way here, by this order and those it goes on from. */
	Set<BlockPos> whole(Set<BlockPos> cut) {
		if (before.isEmpty()) return cut;
		Set<BlockPos> whole = new HashSet<>(before);
		whole.addAll(cut);
		return whole;
	}

	/** The lava block a sound came from: a pop sounds on its top, over the middle; a rumble at its lowest corner. */
	static BlockPos lavaBlock(Vec3 heard) {
		BlockPos at = BlockPos.containing(heard);
		return heard.x == Math.floor(heard.x) && heard.z == Math.floor(heard.z) ? at : at.below();
	}

	/** The lava in the open part of the cut over the feet, heard or seen, or null: only from above does it run after the dig. */
	BlockPos lavaBehind(BlockPos feet, Set<BlockPos> cut, Iterable<Vec3> heard, Predicate<BlockPos> seenLava) {
		for (Vec3 sound : heard) {
			BlockPos at = lavaBlock(sound);
			if (runsAfter(feet, cut, at)) return at;
		}
		for (BlockPos at : cut) if (runsAfter(feet, cut, at) && seenLava.test(at)) return at;
		return null;
	}

	private boolean runsAfter(BlockPos feet, Set<BlockPos> cut, BlockPos at) {
		return at.getY() > feet.getY() && cut.contains(at) && !closedOff.contains(at);
	}

	/**
	 * The cells to fill, highest first: every open cell of the cut that touches the room the dig goes on in, the body's two
	 * cells and those of a next step that turns back under the last one.
	 */
	static List<BlockPos> wayBehind(BlockPos feet, Collection<BlockPos> nextStep, Set<BlockPos> cut, Predicate<BlockPos> open) {
		Set<BlockPos> room = new LinkedHashSet<>(List.of(feet, feet.above()));
		room.addAll(nextStep);
		Set<BlockPos> way = new LinkedHashSet<>();
		for (BlockPos cell : room) for (Direction side : Direction.values()) {
			BlockPos beside = cell.relative(side);
			if (!room.contains(beside) && cut.contains(beside) && open.test(beside)) way.add(beside);
		}
		return way.stream().sorted(Comparator.comparingInt((BlockPos at) -> at.getY()).reversed()).toList();
	}

	boolean running() {
		return running;
	}

	void start(List<BlockPos> way) {
		running = true;
		failed = false;
		closed.clear();
		toClose.clear();
		toClose.addAll(way);
	}

	/** The next cell to fill, or null when none is left. */
	BlockPos next() {
		return toClose.poll();
	}

	void filled(BlockPos at, boolean placed) {
		if (placed) {
			closed.add(at.immutable());
			walls.add(at.immutable());
		} else failed = true;
	}

	/** All cells were tried: the cut behind counts as closed, unless one stayed open and there are tries left. Null when nothing was filled. */
	List<BlockPos> done(BlockPos feet, Set<BlockPos> cut) {
		running = false;
		if (!failed || ++failures >= MAX_FAILURES) closeOff(feet, cut);
		return closed.isEmpty() || failed ? null : List.copyOf(closed);
	}

	/** Broken off with cells still to fill: the next step looks again. */
	void brokenOff() {
		running = false;
	}
}
