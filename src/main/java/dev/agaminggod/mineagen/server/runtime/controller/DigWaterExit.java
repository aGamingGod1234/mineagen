package dev.agaminggod.mineagen.server.runtime.controller;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;

/**
 * A dig whose eyes went under water gets the body out first and then digs on, as a player does: escape's own moves (swim to
 * air, wade up the flooded stair, climb onto the bank) until the body stands dry. It hands back when they find no way out.
 */
final class DigWaterExit {
	interface Escapes { ServerController start(long timeoutMs, long now); }

	/** {@code THERE}: afloat over the place the order leads to, and nothing to dig there. */
	enum State { RUNNING, DRY, THERE, FAILED }

	/** Times one dig gets out and goes on: water met this often is a lake the order leads into. */
	static final int MAX_EXITS = 4;
	static final long EXIT_MS = 45_000L;
	/** dig.swimAshore: times one dig swims off to land it sees. */
	static final int MAX_SWIMS = 3;

	private final Escapes escapes;
	private ServerController child;
	private BlockPos wentUnder;
	private int exits;
	private String how = "", noShore = "";
	private int swims;
	private boolean swam;
	private BlockPos column;
	private final List<BlockPos> refusedLand = new java.util.ArrayList<>();
	private final java.util.Set<BlockPos> plugged = new java.util.HashSet<>();

	DigWaterExit(Escapes escapes) {
		this.escapes = escapes;
	}

	/** Off unless -Dmineagen.dig.leaveWater=true. */
	static boolean enabled() {
		return dev.agaminggod.mineagen.server.Switches.get("dig.leaveWater");
	}

	boolean running() {
		return child != null;
	}

	/** Whether the dig handles this tick by getting out, instead of stopping for the eyes under water. */
	boolean handles(ServerPlayer player) {
		return running() || player.isUnderWater() && more();
	}

	boolean more() {
		return exits < MAX_EXITS;
	}

	/** Where the order leads, when it began afloat and may end in open water there; null for none. */
	void leadsTo(BlockPos column) {
		this.column = column;
	}

	State tick(ServerPlayer player, long now, long leftMs) {
		if (child == null) {
			exits++;
			swam = false;
			wentUnder = player.blockPosition();
			child = escapes.start(Math.max(1L, Math.min(EXIT_MS, leftMs)), now);
		}
		if (dry(player)) return out(player);
		ServerController.TickResult result = child.tick(player, now);
		if (result.state() == ServerController.State.RUNNING) return State.RUNNING;
		ServerController ended = child;
		cancel(player);
		if (dry(player)) return out(player);
		if (ended instanceof ShoreSwim swim) {
			if (result.state() == ServerController.State.SUCCEEDED) {
				if (swim.toColumn()) return State.THERE;
				child = escapes.start(Math.max(1L, Math.min(EXIT_MS, leftMs)), now);
				return State.RUNNING;
			}
			if (swim.swims() && swims < MAX_SWIMS) return swimAshore(player, leftMs);
			how = noShore + "; " + result.message();
			return State.FAILED;
		}
		how = result.reasonCode() + ": " + result.message();
		if (!"ESCAPE_NO_SHORE".equals(result.reasonCode()) || !ShoreSwim.enabled() || swims >= MAX_SWIMS) return State.FAILED;
		noShore = how;
		return swimAshore(player, leftMs);
	}

	/** Out on dry ground: the land that let it out may do so again. */
	private State out(ServerPlayer player) {
		cancel(player);
		refusedLand.clear();
		return State.DRY;
	}

	/** Out to land further off than the way out looks, or over open water to where the order leads. */
	private State swimAshore(ServerPlayer player, long leftMs) {
		swims++;
		swam = true;
		BlockPos over = column != null && ShoreSwim.openWater(player, column, leftMs) ? column : null;
		if (over != null) column = null;
		child = new ShoreSwim(over, refusedLand, leftMs);
		return State.RUNNING;
	}

	private static boolean dry(ServerPlayer player) {
		return player.onGround() && !player.isInWater() && !player.isUnderWater();
	}

	/** Whether the body swims up to get onto a bank; holding jump beside a lower one lifts it past the way out. */
	static boolean risesTo(int bankY, double bodyY) {
		return bodyY < bankY + 0.1D;
	}

	/** Ticks more for a push onto a lower bank: a body in water sinks about a block in 45 (crouching does not hurry it on the server). */
	static int sinkTicks(int bankY, double bodyY) {
		return enabled() ? sinkTicksFor(bankY, bodyY) : 0;
	}

	static int sinkTicksFor(int bankY, double bodyY) {
		return (int) Math.ceil(Math.max(0.0D, bodyY - bankY) * 45.0D);
	}

	/** Whether this way out has looked for land out of the escape's own reach. */
	boolean swamAshore() {
		return swam;
	}

	/** Looking for that land or swimming to it now, over open water. */
	boolean swimsOff() {
		return child instanceof ShoreSwim;
	}

	String how() {
		return how;
	}

	BlockPos wentUnder() {
		return wentUnder;
	}

	/** Whether a way out put a block there against the water. */
	boolean holdsBack(BlockPos cell) {
		return plugged.contains(cell);
	}

	void cancel(ServerPlayer player) {
		if (child instanceof ServerEscapeController escape) plugged.addAll(escape.plugged());
		if (child != null) child.cancel(player);
		child = null;
	}

	void resumed(ServerPlayer player) {
		if (child != null) child.resumed(player);
	}

	/** The headings to dig on in, best first: {@link #onward}, straight away from the water, the other side; never back at it. */
	static List<Direction> ways(BlockPos wentUnder, BlockPos dry, Direction heading, Direction toward) {
		Direction first = onward(wentUnder, dry, heading, toward), away = away(wentUnder, dry);
		return away == null ? List.of(first, first.getClockWise(), first.getCounterClockWise(), first.getOpposite())
				: java.util.stream.Stream.of(first, away, away.getClockWise(), away.getCounterClockWise()).distinct().toList();
	}

	private static Direction away(BlockPos wentUnder, BlockPos dry) {
		int dx = dry.getX() - wentUnder.getX(), dz = dry.getZ() - wentUnder.getZ();
		if (dx == 0 && dz == 0) return null;
		return Math.abs(dx) >= Math.abs(dz) ? dx > 0 ? Direction.EAST : Direction.WEST : dz > 0 ? Direction.SOUTH : Direction.NORTH;
	}

	/**
	 * The heading to dig on in from {@code dry}: to one side of the way out, so the new cut neither runs back at the water
	 * nor under the way out; the side nearer the target when there is one. Water left straight up or down keeps the heading.
	 */
	static Direction onward(BlockPos wentUnder, BlockPos dry, Direction heading, Direction toward) {
		Direction away = away(wentUnder, dry);
		if (away == null) return heading;
		if (toward == away) return away;
		return toward == away.getCounterClockWise() ? toward : away.getClockWise();
	}

	static List<Direction> sides(Direction heading, Direction back) {
		return java.util.stream.Stream.of(heading.getClockWise(), heading.getCounterClockWise(), heading.getOpposite()).filter(side -> side != back).toList();
	}
}
