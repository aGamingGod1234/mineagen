package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView.Cell;
import dev.agaminggod.mineagen.server.WorldMemory;
import dev.agaminggod.mineagen.server.perception.VoidColumn;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * body.holdInWater: the edge guard lets go of a body the moment it touches water, also of a crouch it already held. Flowing
 * water then carries a body that presses no key over the edge beside it: water it poured at its own feet, or water its own dig
 * let in. With this on, a body that stands in flowing water walks up the current and crouches near the lip, where vanilla clips
 * the slide, while a deadly drop, or a fall that costs half its health, lies down the current. Water that falls far enough down
 * is ridden as before, and a body somebody moves is left alone.
 */
final class HoldInWater {
	static boolean ON = dev.agaminggod.mineagen.server.Switches.get("body.holdInWater");
	/** How far down the current a drop is looked for, and how near one the body crouches (its slide is then clipped). */
	private static final double[] REACHES = {0.35D, 0.7D, 1.05D, 1.4D, 2.0D, 2.7D};
	static final double CROUCH_WITHIN = 0.7D;
	/** A current weaker than this (summed over the water touching the feet) does not carry the body. */
	private static final double STILL = 1.0E-3D;
	/** A fall that takes this part of the health left is held against like a deadly one. */
	static final double COSTLY_PART = 0.5D;
	private static final int LOOK_TICKS = 4, LOG_AGAIN_TICKS = 100;
	private static final Logger LOGGER = LoggerFactory.getLogger("mineagen/hold-in-water");
	private static final Map<ServerPlayer, Memory> MEMORY = WorldMemory.perBody();

	static final class Memory {
		private Pull pull;
		private int wait, held = -1;
	}

	/** The drop the water carries this body to: how far off, the heading it is carried in, and what lies below. */
	record Pull(double at, double x, double z, BrinkGuard.Fall below) {
	}

	/** The keys that hold the body, and whether the hold begins with them. */
	record Held(float forward, float strafe, boolean crouch, boolean begins, BrinkGuard.Fall below) {
	}

	private HoldInWater() {
	}

	/**
	 * The keys that hold {@code player} against the water, or null: somebody moves it ({@code idle} false), the water stands
	 * still, or carries it nowhere bad. A body whose order works at this very spot keeps its place until the lip is near.
	 */
	static synchronized Held held(ServerPlayer player, boolean idle, boolean working) {
		if (!idle || !player.isAlive() || player.isSpectator() || player.getAbilities().flying || player.isPassenger()
				|| player.isFallFlying() || !player.isInWater() || player.isUnderWater() || player.isInLava() || !player.onGround()) {
			MEMORY.remove(player);
			return null;
		}
		Memory memory = MEMORY.computeIfAbsent(player, ignored -> new Memory());
		if (memory.wait-- <= 0) {
			memory.pull = pull(player);
			memory.wait = LOOK_TICKS;
		}
		Pull pull = memory.pull;
		if (pull == null || working && !near(pull)) return null;
		AABB back = player.getBoundingBox().move(-pull.x() * CROUCH_WITHIN, 0.0D, -pull.z() * CROUCH_WITHIN);
		boolean room = !BrinkGuard.unsupported(player, -pull.x() * CROUCH_WITHIN, -pull.z() * CROUCH_WITHIN)
				&& player.level().noCollision(player, back.deflate(1.0E-3D));
		float[] keys = room ? BrinkGuard.keysToward(player.getYRot(), -pull.x(), -pull.z()) : new float[] {0.0F, 0.0F};
		boolean begins = memory.held < 0 || player.tickCount - memory.held > LOG_AGAIN_TICKS;
		memory.held = player.tickCount;
		if (begins) LOGGER.info("HOLD_IN_WATER at={} lip={} below={} drop={}", player.blockPosition().toShortString(), pull.at(),
				pull.below().unknown() ? "unseen" : pull.below().below(), pull.below().drop());
		return new Held(keys[0], keys[1], near(pull), begins, pull.below());
	}

	static boolean near(Pull pull) {
		return pull.at() <= CROUCH_WITHIN;
	}

	/** Null in still water, with a way down that costs little, or where falling water reaches far enough down to ride it. */
	private static Pull pull(ServerPlayer player) {
		Vec3 flow = flow(player);
		if (flow == null) return null;
		AABB box = player.getBoundingBox();
		WalkabilityView[] world = new WalkabilityView[1];
		return pull(box, flow, shifted -> !player.level().noCollision(player, shifted.deflate(1.0E-3D)),
				shifted -> BrinkGuard.unsupported(player, shifted.minX - box.minX, shifted.minZ - box.minZ), shifted -> {
					if (world[0] == null) world[0] = ObservedTerrain.of(player);
					return below(world[0], shifted, player.level().getMinY(), (x, y, z) -> VoidColumn.below(player.level(), x, y, z),
							(player.getHealth() + player.getAbsorptionAmount()) * COSTLY_PART);
				});
	}

	static Pull pull(AABB box, Vec3 flow, Predicate<AABB> blocked, Predicate<AABB> unsupported, Function<AABB, BrinkGuard.Fall> below) {
		Pull nearest = null;
		// The current itself and an eighth turn to each side: water turns at the next cell.
		for (int turn = -1; turn <= 1; turn++) {
			double angle = Math.atan2(flow.z, flow.x) + turn * Math.PI / 4.0D, x = Math.cos(angle), z = Math.sin(angle);
			for (double reach : REACHES) {
				if (nearest != null && reach >= nearest.at) break;
				AABB shifted = box.move(x * reach, 0.0D, z * reach);
				if (blocked.test(shifted)) break;
				if (!unsupported.test(shifted)) continue;
				BrinkGuard.Fall fall = below.apply(shifted);
				if (fall != null) nearest = new Pull(reach, x, z, fall);
				break;
			}
		}
		return nearest;
	}

	/** What a body leaving the edge meets. Water under it carries it down gently as far as that water reaches by now. */
	static BrinkGuard.Fall below(WalkabilityView world, AABB box, int minY, BrinkGuard.VoidProbe voids, double health) {
		int feetY = Mth.floor(box.minY + 1.0E-4D), wet = 0;
		for (int x = Mth.floor(box.minX + 1.0E-7D); x <= Mth.floor(box.maxX - 1.0E-7D); x++) {
			for (int z = Mth.floor(box.minZ + 1.0E-7D); z <= Mth.floor(box.maxZ - 1.0E-7D); z++) {
				int depth = 0;
				while (depth < SafeStep.MAX_COUNTED_DROP && world.cellAt(new GridPosition(x, feetY - depth - 1, z)) == Cell.WATER) depth++;
				wet = Math.max(wet, depth);
			}
		}
		return BrinkGuard.fall(world, box.move(0.0D, -wet, 0.0D), minY, voids, 0.0D, health);
	}

	/** The horizontal pull of the water touching the feet, or null when there is none to speak of. */
	private static Vec3 flow(ServerPlayer player) {
		AABB box = player.getBoundingBox();
		int y = Mth.floor(box.minY + 1.0E-3D);
		double fx = 0.0D, fz = 0.0D;
		for (int x = Mth.floor(box.minX + 1.0E-3D); x <= Mth.floor(box.maxX - 1.0E-3D); x++) {
			for (int z = Mth.floor(box.minZ + 1.0E-3D); z <= Mth.floor(box.maxZ - 1.0E-3D); z++) {
				BlockPos at = new BlockPos(x, y, z);
				FluidState fluid = player.level().getFluidState(at);
				if (!fluid.is(FluidTags.WATER)) continue;
				Vec3 one = fluid.getFlow(player.level(), at);
				fx += one.x;
				fz += one.z;
			}
		}
		if (Math.hypot(fx, fz) >= STILL) return new Vec3(fx, 0.0D, fz);
		// Between two currents that cancel out the body still coasts the way it was going.
		Vec3 motion = player.getDeltaMovement();
		return Math.hypot(motion.x, motion.z) >= BrinkGuard.SETTLED_SPEED ? new Vec3(motion.x, 0.0D, motion.z) : null;
	}
}
