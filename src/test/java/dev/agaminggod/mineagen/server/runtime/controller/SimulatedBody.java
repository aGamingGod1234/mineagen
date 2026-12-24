package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Vanilla's walk, sprint, jump, crouch at an edge, fall and hit for a test body among whole blocks, on
 * {@link EndermanHuntTickVerification}'s level. The held keys pass through {@link BrinkGuard} first, as in the game.
 */
class SimulatedBody {
	private static final double WIDTH = 0.6D, HEIGHT = 1.8D;
	private static final DamageSource FALL = new DamageSource(Holder.direct(new DamageType("fall", 0.1F)));
	final EndermanHuntTickVerification.Fixture fixture;
	final ServerPlayer player;
	Vec3 at, speed = Vec3.ZERO;
	boolean ground = true;
	boolean burned;
	float hurt;
	/** The keys the last tick moved with, after the guard. */
	BrinkGuard.Keys guarded;
	private boolean crouched, sprinting;
	private AgentInputState before;
	private double fell;

	SimulatedBody(EndermanHuntTickVerification.Fixture fixture, BlockPos start) throws Exception {
		this.fixture = fixture;
		this.player = fixture.player;
		at = Vec3.atBottomCenterOf(start);
		fixture.level.blocks.clear();
		fixture.level.terrain = null;
		fixture.body.health(20.0F);
		fixture.body.lava(false);
		fixture.body.lastDamage(null);
		player.setXRot(0.0F);
		player.hurtTime = 0;
		BrinkGuard.inputChanged(player);
		put();
		pass(200);
	}

	void pass(int ticks) {
		fixture.level.time += ticks;
		fixture.now += ticks * 50L;
		player.tickCount += ticks;
	}

	void set(BlockPos cell, Block block) {
		fixture.level.blocks.put(cell, block.defaultBlockState());
	}

	boolean solid(BlockPos cell) {
		BlockState state = fixture.level.getBlockState(cell);
		return !state.isAir() && state.getFluidState().isEmpty();
	}

	/** One game tick of a body holding these keys. */
	void live(AgentInputState keys) throws Exception {
		if (keys != null) {
			look(keys.yaw());
			player.setXRot(keys.pitch());
		}
		// The shift key follows the input when that changes; between changes the guard may hold it.
		boolean shift = keys != null && keys.sneak();
		if (before == null ? keys != null : keys == null || before.sneak() != shift) crouched = shift;
		before = keys;
		fixture.body.crouched(crouched);
		boolean jump = keys != null && keys.jump();
		guarded = BrinkGuard.tick(player, keys == null ? 0.0F : keys.forward(), keys == null ? 0.0F : keys.strafe(), shift, jump,
				keys != null && keys.use(), keys == null ? BrinkGuard.InputPresence.NONE : jump || keys.attack() || keys.use()
				? BrinkGuard.InputPresence.ACTION : BrinkGuard.InputPresence.CONTROL, keys != null && keys.sprint() && !shift);
		boolean sneak = crouched = guarded.sneak();
		sprinting = keys != null && keys.sprint() && !sneak && guarded.forward() > 0.0F;
		double slow = 0.98D * (sneak ? 0.3D : 1.0D), forward = guarded.forward() * slow, strafe = guarded.strafe() * slow;
		double length = Math.hypot(forward, strafe);
		if (length > 1.0D) {
			forward /= length;
			strafe /= length;
		}
		act(keys);
		double sin = Math.sin(Math.toRadians(player.getYRot())), cos = Math.cos(Math.toRadians(player.getYRot()));
		// Vanilla takes a crawl of under 0.003 as standing.
		speed = new Vec3(Math.abs(speed.x) < 0.003D ? 0.0D : speed.x, speed.y, Math.abs(speed.z) < 0.003D ? 0.0D : speed.z);
		if (jump && !guarded.jumpRefused() && ground)
			speed = new Vec3(speed.x - (sprinting ? 0.2D * sin : 0.0D), 0.42D, speed.z + (sprinting ? 0.2D * cos : 0.0D));
		double push = (ground ? 0.1D : 0.02D) * (sprinting ? 1.3D : 1.0D);
		double vx = speed.x + (strafe * cos - forward * sin) * push, vy = speed.y, vz = speed.z + (forward * cos + strafe * sin) * push;
		// A crouched body stops at an edge.
		if (sneak && ground && vy <= 0.0D) {
			while (vx != 0.0D && free(at.add(vx, -0.6D, 0.0D))) vx = nearer(vx);
			while (vz != 0.0D && free(at.add(0.0D, -0.6D, vz))) vz = nearer(vz);
			while (vx != 0.0D && vz != 0.0D && free(at.add(vx, -0.6D, vz))) {
				vx = nearer(vx);
				vz = nearer(vz);
			}
		}
		double movedY = slide(1, vy);
		boolean landed = vy < 0.0D && movedY != vy;
		if (movedY < 0.0D) fell -= movedY;
		double movedX, movedZ;
		if (Math.abs(vx) < Math.abs(vz)) {
			movedZ = slide(2, vz);
			movedX = slide(0, vx);
		} else {
			movedX = slide(0, vx);
			movedZ = slide(2, vz);
		}
		double drag = ground ? 0.546D : 0.91D;
		speed = new Vec3(movedX == vx ? vx * drag : 0.0D, ((movedY == vy ? vy : 0.0D) - 0.08D) * 0.98D, movedZ == vz ? vz * drag : 0.0D);
		ground = landed;
		if (landed) {
			float damage = Mth.ceil(fell - 3.0D - 1.0E-6D);
			if (damage > 0.0F) {
				hurt += damage;
				fixture.body.lastDamage(FALL);
				fixture.body.health(player.getHealth() - damage);
			}
			fell = 0.0D;
		}
		if (player.hurtTime > 0) player.hurtTime--;
		put();
		AABB box = player.getBoundingBox();
		for (BlockPos cell : BlockPos.betweenClosed(BlockPos.containing(box.minX, box.minY, box.minZ), BlockPos.containing(box.maxX, box.maxY, box.maxZ))) {
			BlockState touched = fixture.level.getBlockState(cell);
			if (touched.is(Blocks.LAVA)) burned = true;
			else if (touched.is(Blocks.WATER)) fell = 0.0D;
		}
	}

	/** What the hands do this tick, before the body moves. */
	void act(AgentInputState keys) {
	}

	/** A mob's hit from that side, as vanilla's knockback of 0.4. */
	void hit(double fromX, double fromZ) throws Exception {
		double x = at.x - fromX, z = at.z - fromZ, length = Math.hypot(x, z);
		speed = new Vec3(speed.x / 2.0D + x / length * 0.4D, ground ? Math.min(0.4D, speed.y / 2.0D + 0.4D) : speed.y, speed.z / 2.0D + z / length * 0.4D);
		player.hurtTime = 10;
		put();
	}

	private static double nearer(double way) {
		return Math.abs(way) < 0.05D ? 0.0D : way - Math.signum(way) * 0.05D;
	}

	void look(float yaw) {
		player.setYRot(yaw);
		player.setYHeadRot(yaw);
	}

	void put() throws Exception {
		fixture.move(at);
		player.setDeltaMovement(speed);
		player.fallDistance = fell;
		fixture.body.airborne(!ground);
		fixture.body.crouched(crouched);
	}

	boolean free(Vec3 feet) {
		for (BlockPos cell : BlockPos.betweenClosed(Mth.floor(feet.x - WIDTH / 2.0D + 1.0E-7D), Mth.floor(feet.y + 1.0E-7D), Mth.floor(feet.z - WIDTH / 2.0D + 1.0E-7D),
				Mth.floor(feet.x + WIDTH / 2.0D - 1.0E-7D), Mth.floor(feet.y + HEIGHT - 1.0E-7D), Mth.floor(feet.z + WIDTH / 2.0D - 1.0E-7D)))
			if (solid(cell)) return false;
		return true;
	}

	/** Moves along one axis up to the first wall, and says how far. */
	private double slide(int axis, double distance) {
		if (distance == 0.0D) return 0.0D;
		Vec3 to = moved(axis, distance);
		if (free(to)) {
			at = to;
			return distance;
		}
		// Against the face: the body's leading side stops at a whole block.
		double side = axis == 1 ? distance > 0.0D ? HEIGHT : 0.0D : Math.signum(distance) * WIDTH / 2.0D;
		double now = (axis == 0 ? at.x : axis == 1 ? at.y : at.z) + side;
		double face = distance > 0.0D ? Math.ceil(now - 1.0E-7D) : Math.floor(now + 1.0E-7D);
		double left = face - now;
		at = moved(axis, left);
		return Math.abs(left) < 1.0E-7D ? 0.0D : left;
	}

	private Vec3 moved(int axis, double distance) {
		return at.add(axis == 0 ? distance : 0.0D, axis == 1 ? distance : 0.0D, axis == 2 ? distance : 0.0D);
	}

	/** Looks afresh at a world just set up, and stands in it until the guard has let go of the last one. */
	void lookRound() throws Exception {
		SeenTerrain.forget(player);
		for (int tick = 0; tick < 15; tick++) {
			pass(1);
			live(null);
		}
		SeenTerrain.of(player);
	}
}
