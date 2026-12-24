package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import dev.agaminggod.mineagen.server.perception.SeenTerrainLessons;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputRuntime;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;

/**
 * A cornered body, tick by tick: it waits behind its shield, walls itself in when outnumbered at low health, fights what is
 * in reach, says what happened, and lets go of every key when it ends. On {@link EndermanHuntTickVerification}'s level and body.
 */
public final class CorneredStandVerification {
	private static final Vec3 SPOT = new Vec3(0.5D, 64.0D, 0.5D);
	private static final BlockPos FEET = BlockPos.containing(SPOT);
	private static int assertions;

	private CorneredStandVerification() {
	}

	public static int verify() throws Exception {
		assertions = 0;
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		Map<ServerPlayer, Object> seenPlayers = EndermanHuntTickVerification.seenTerrainPlayers();
		Field sweptAt = SeenTerrain.class.getDeclaredField("sweptAt");
		sweptAt.setAccessible(true);
		Map<ServerPlayer, Object> savedPlayers = new IdentityHashMap<>(seenPlayers);
		long savedSweptAt = sweptAt.getLong(null);
		seenPlayers.clear();
		var bare = SpawnerHoldTickVerification.bindBareItems();
		try (var fixture = EndermanHuntTickVerification.Fixture.create()) {
			fixture.player.setId(30_004);
			verifyWaiting(fixture);
			verifyWalls(fixture);
			verifyWallsGivenUp(fixture);
			verifyShots(fixture);
			verifyWhomItFaces(fixture);
			verifyFight(fixture);
		} finally {
			SpawnerHoldTickVerification.unbind(bare);
			seenPlayers.clear();
			seenPlayers.putAll(savedPlayers);
			sweptAt.setLong(null, savedSweptAt);
		}
		return assertions;
	}

	private static void verifyWaiting(EndermanHuntTickVerification.Fixture fixture) throws Exception {
		scene(fixture, 12.0F, true, 7.0D);
		var stand = new CorneredStand(null, null, fixture.player, fixture.now).holdGround();
		check(!CorneredStand.standing(fixture.player) && !CorneredStand.standing(null), "nobody stands ground before the first tick");
		for (int tick = 0; tick < 40; tick++) {
			running(tick(fixture, stand), "waiting for a mob out of reach");
			AgentInputState keys = keys(fixture).orElseThrow();
			check(keys.use() && !keys.attack() && !keys.jump() && !keys.sprint() && keys.forward() == 0.0F && keys.strafe() == 0.0F, "the shield is up and the feet are still: " + keys);
			check(Math.abs(keys.yaw() + 90.0F) < 85.0F, "it turns to the mob in the east: " + keys.yaw());
		}
		check(CorneredStand.standing(fixture.player), "the reflexes know the body stands its ground");
		mobsLeave(fixture);
		for (int tick = 0; tick < 30; tick++) {
			running(tick(fixture, stand), "the mob is gone, for " + tick * 50 + " ms");
			check(!keys(fixture).orElseThrow().use(), "the shield comes down once nothing is there");
		}
		ended(fixture, tick(fixture, stand), ServerController.State.SUCCEEDED, "STOOD_GROUND",
				"stood ground and fought; no threat left; 0 fight(s), 0 kill(s); health 12.0 -> 12.0; shield up 2.0 s while waiting");

		// Without a shield the hand stays down and nothing is said of one.
		scene(fixture, 12.0F, false, 7.0D);
		stand = new CorneredStand(null, null, fixture.player, fixture.now).holdGround();
		running(tick(fixture, stand), "waiting without a shield");
		check(!keys(fixture).orElseThrow().use(), "no shield, no use key");
		check(stand.facts(fixture.player).equals("; 0 fight(s), 0 kill(s); health 12.0 -> 12.0"), "nothing is said of a shield: " + stand.facts(fixture.player));
		stand.cancel(fixture.player);
		check(keys(fixture).isEmpty() && !CorneredStand.standing(fixture.player), "a stand called off lets go of the keys");
	}

	private static void verifyWalls(EndermanHuntTickVerification.Fixture fixture) throws Exception {
		var walls = new Walls();
		// One mob, or enough health: it waits behind the shield instead.
		for (int calm = 0; calm < 2; calm++) {
			if (calm == 0) scene(fixture, 9.0F, true, 6.0D);
			else scene(fixture, 10.5F, true, 6.0D, 7.0D);
			var stand = new CorneredStand(null, walls, fixture.player, fixture.now).holdGround();
			for (int tick = 0; tick < 5; tick++) running(tick(fixture, stand), "waiting");
			check(walls.built.isEmpty(), calm == 0 ? "one mob is not outnumbered" : "10.5 health is not low for two mobs");
			stand.cancel(fixture.player);
		}

		scene(fixture, 9.0F, true, 6.0D, 7.0D);
		var stand = new CorneredStand(null, walls, fixture.player, fixture.now).holdGround();
		running(tick(fixture, stand), "the walls are begun");
		check(walls.built.equals(List.of(FEET + " open west of minecraft:cobblestone")), "walled in where it stands, the side to the mobs first: " + walls.built);
		check(keys(fixture).isEmpty(), "the building has the keys to itself");
		for (int tick = 0; tick < 3; tick++) running(tick(fixture, stand), "building");
		check(walls.ticks == 3 && walls.cancels == 0, "the building goes on: " + walls.ticks + " ticks");
		walls.next = ServerController.TickResult.failed("CELL_BLOCKED", "a mob stands where a wall goes", 0.0D);
		long failedAt = fixture.now + 50L;
		running(tick(fixture, stand), "walls failed, still standing ground");
		check(walls.cancels == 1, "the failed building is put away");
		walls.next = ServerController.TickResult.running(0.5D);
		int waited = 0;
		while (walls.built.size() == 1 && waited < 100) {
			running(tick(fixture, stand), "waiting to try the walls again");
			waited++;
		}
		check(fixture.now - failedAt == 3_000L, "the walls are tried again 3 seconds later, not after " + (fixture.now - failedAt) + " ms");
		walls.next = ServerController.TickResult.succeeded("BUILT", "four walls and a roof");
		ended(fixture, tick(fixture, stand), ServerController.State.SUCCEEDED, "WALLED_IN",
				"outnumbered at low health, so walled in where it stood: four walls and a roof; 0 fight(s), 0 kill(s); health 9.0 -> 9.0; shield up 3.0 s while waiting"
				+ "; walling in failed once: CELL_BLOCKED");
		check(walls.cancels == 2, "the finished building is put away");

		// A mob a step away: the walls go up one cell back, where that cell was seen open.
		for (int seen = 0; seen < 2; seen++) {
			walls = new Walls();
			scene(fixture, 9.0F, true, 2.8D, 7.0D);
			List<BlockPos> back = List.of(FEET.west().below(), FEET.west(), FEET.west().above());
			teach(fixture, seen == 1 ? back : List.of());
			if (seen == 0) for (BlockPos cell : back) fixture.level.blocks.put(cell, net.minecraft.world.level.block.Blocks.STONE.defaultBlockState());
			stand = new CorneredStand(null, walls, fixture.player, fixture.now).holdGround();
			running(tick(fixture, stand), "the walls are begun");
			check(walls.built.equals(List.of((seen == 1 ? FEET.west() : FEET) + " open west of minecraft:cobblestone")), "walls with a mob a step away: " + walls.built);
			stand.cancel(fixture.player);
		}
	}

	private static void verifyWallsGivenUp(EndermanHuntTickVerification.Fixture fixture) throws Exception {
		var walls = new Walls();
		scene(fixture, 9.0F, true, 6.0D, 7.0D);
		var stand = new CorneredStand(null, walls, fixture.player, fixture.now).holdGround();
		running(tick(fixture, stand), "the walls are begun");
		stand.cancel(fixture.player);
		check(walls.cancels == 1, "a stand called off stops its building");
		check(!CorneredStand.standing(fixture.player), "and stands its ground no longer");
		stand.cancel(fixture.player);
		check(walls.cancels == 1, "once");
	}

	/** Two hits from out of reach are an archer's: walls. Two from a mob in reach are fought out. */
	private static void verifyShots(EndermanHuntTickVerification.Fixture fixture) throws Exception {
		for (double distance : new double[] {7.0D, 3.0D}) {
			var walls = new Walls();
			scene(fixture, 20.0F, true, distance);
			var shooter = (net.minecraft.world.entity.LivingEntity) fixture.level.entities.getLast();
			var stand = new CorneredStand(null, walls, fixture.player, fixture.now).holdGround();
			running(tick(fixture, stand), "before any hit");
			fixture.player.setLastHurtByMob(shooter);
			fixture.body.health(17.0F);
			running(tick(fixture, stand), "hit once");
			for (int tick = 0; tick < 10; tick++) running(tick(fixture, stand), "after one hit");
			check(walls.built.isEmpty(), "one hit is no reason for walls");
			fixture.body.health(14.0F);
			running(tick(fixture, stand), "hit twice");
			check(walls.built.size() == (distance > 3.5D ? 1 : 0), "hit twice from " + distance + " blocks away: " + walls.built);
			if (distance > 3.5D) {
				walls.next = ServerController.TickResult.succeeded("BUILT", "four walls and a roof");
				ended(fixture, tick(fixture, stand), ServerController.State.SUCCEEDED, "WALLED_IN",
						"shot while no threat was in reach, so walled in where it stood: four walls and a roof; 0 fight(s), 0 kill(s); health 20.0 -> 14.0; shield up 0.6 s while waiting");
			} else {
				stand.cancel(fixture.player);
			}
			fixture.player.setLastHurtByMob(null);
		}
	}

	/** The nearest mob, or the one the stand is about even when another is nearer: one is east of the body, one south. */
	private static void verifyWhomItFaces(EndermanHuntTickVerification.Fixture fixture) throws Exception {
		for (boolean named : new boolean[] {false, true}) {
			scene(fixture, 20.0F, true, 7.0D);
			Entity east = fixture.level.entities.getLast();
			fixture.enderman(SPOT.add(0.0D, 0.0D, 5.0D), fixture.player);
			var stand = new CorneredStand(named ? east : null, null, fixture.player, fixture.now).holdGround();
			running(tick(fixture, stand), "two mobs out of reach");
			float yaw = keys(fixture).orElseThrow().yaw();
			check(named ? yaw < -5.0F : Math.abs(yaw) < 1.0F, "faces the " + (named ? "one it stands against" : "nearest") + ": " + yaw);
			stand.cancel(fixture.player);
		}
	}

	private static void verifyFight(EndermanHuntTickVerification.Fixture fixture) throws Exception {
		scene(fixture, 20.0F, true, 2.0D);
		fixture.player.setYRot(-90.0F);
		var hits = new ArrayList<Entity>();
		fixture.body.onHit(hits::add);
		var stand = new CorneredStand(null, null, fixture.player, fixture.now).holdGround();
		for (int tick = 0; tick < 30; tick++) running(tick(fixture, stand), "fighting");
		check(stand.facts(fixture.player).startsWith("; 1 fight(s), 0 kill(s); health 20.0 -> 20.0"), "one fight: " + stand.facts(fixture.player));
		check(!hits.isEmpty(), "a mob in reach is hit");
		check(keys(fixture).isPresent(), "the fight holds the keys");
		stand.cancel(fixture.player);
		check(keys(fixture).isEmpty(), "a stand called off in a fight lets go of the keys: " + keys(fixture));
		fixture.body.onHit(null);
	}

	/** A body at {@link #SPOT}, and a mob after it at each of these distances to the east. */
	private static void scene(EndermanHuntTickVerification.Fixture fixture, float health, boolean shield, double... mobs) throws Exception {
		mobsLeave(fixture);
		fixture.level.blocks.clear();
		fixture.move(SPOT);
		fixture.body.health(health);
		fixture.player.setYRot(0.0F);
		fixture.player.setXRot(0.0F);
		fixture.player.getInventory().setItem(net.minecraft.world.entity.player.Inventory.SLOT_OFFHAND, shield ? new ItemStack(Items.SHIELD) : ItemStack.EMPTY);
		for (double distance : mobs) fixture.enderman(SPOT.add(distance, 0.0D, 0.0D), fixture.player);
		teach(fixture, List.of());
	}

	private static void teach(EndermanHuntTickVerification.Fixture fixture, List<BlockPos> cells) throws Exception {
		fixture.level.time += 5L;
		SeenTerrain.forget(fixture.player);
		SeenTerrain.of(fixture.player);
		Object state = EndermanHuntTickVerification.seenTerrainPlayers().get(fixture.player);
		Field memory = state.getClass().getDeclaredField("memory");
		memory.setAccessible(true);
		SeenTerrainLessons.teach(memory.get(state), cells, fixture.level::getBlockState, fixture.level.time);
	}

	private static void mobsLeave(EndermanHuntTickVerification.Fixture fixture) {
		fixture.level.entities.removeIf(entity -> entity != fixture.player);
	}

	private static ServerController.TickResult tick(EndermanHuntTickVerification.Fixture fixture, CorneredStand stand) {
		fixture.level.time++;
		fixture.now += 50L;
		return stand.tick(fixture.player, fixture.now);
	}

	private static Optional<AgentInputState> keys(EndermanHuntTickVerification.Fixture fixture) {
		return AgentInputRuntime.controller(fixture.player).currentState(AgentInputRuntime.requireAgentId(fixture.player));
	}

	private static void running(ServerController.TickResult result, String what) {
		check(result.state() == ServerController.State.RUNNING, what + ": " + result);
	}

	private static void ended(EndermanHuntTickVerification.Fixture fixture, ServerController.TickResult result, ServerController.State state, String code, String message) {
		check(result.state() == state && result.reasonCode().equals(code) && result.message().equals(message), "ends as told: " + result);
		check(keys(fixture).isEmpty() && !CorneredStand.standing(fixture.player), "an ended stand lets go of the keys and of the body");
	}

	private static void check(boolean condition, String what) {
		assertions++;
		if (!condition) throw new AssertionError(what);
	}

	/** Hands that carry cobblestone, and a building that does as told. */
	private static final class Walls implements ServerFightUntilController.Roofing, ServerController {
		final List<String> built = new ArrayList<>();
		TickResult next = TickResult.running(0.5D);
		int ticks, cancels;

		@Override public String blockItem(ServerPlayer body) { return "minecraft:cobblestone"; }
		@Override public ServerController shelter(BlockPos center, Direction opening, String itemId, boolean sneak, long timeoutMs, long now) { throw new AssertionError("no doorway"); }
		@Override public ServerController seal(BlockPos center, Direction opening, String itemId, long timeoutMs, long now) {
			built.add(center + " open " + opening.getSerializedName() + " of " + itemId);
			return this;
		}
		@Override public Vec3 aim(ServerPlayer body, BlockPos at, Direction face, String itemId) { return null; }
		@Override public String place(ServerPlayer body, BlockPos at, Direction face, String itemId) { return null; }
		@Override public TickResult tick(ServerPlayer player, long now) {
			ticks++;
			return next;
		}
		@Override public void cancel(ServerPlayer player) { cancels++; }
	}
}
