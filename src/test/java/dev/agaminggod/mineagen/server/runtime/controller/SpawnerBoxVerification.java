package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.compat.McEntityTypes;
import dev.agaminggod.mineagen.server.perception.ObservedDrops;
import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import dev.agaminggod.mineagen.server.perception.SeenTerrainLessons;
import dev.agaminggod.mineagen.server.runtime.ServerProtectionPolicy;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputRuntime;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.AttributeMap;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Blaze;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * The box the body fights blazes from, played as it is lived: each tick its keys move a body that walls stop, and what
 * is checked is where that body goes, looks and stands. In all four directions, with a straight doorway and one that
 * turns a corner. On {@link EndermanHuntTickVerification}'s level and body.
 */
public final class SpawnerBoxVerification {
	private static final double WALK = 0.2D;
	private static final BlockPos CELL = new BlockPos(37, 64, -58);
	private static int assertions, bodies;
	/** What went wrong in which scene: one run tells of all of them. */
	private static final List<String> WRONG = new ArrayList<>();

	private SpawnerBoxVerification() {
	}

	private interface Scene {
		void play(Direction door, Direction mouth) throws Exception;
	}

	public static int verify() throws Exception {
		assertions = 0;
		WRONG.clear();
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		Map<ServerPlayer, Object> seenPlayers = EndermanHuntTickVerification.seenTerrainPlayers();
		Field sweptAt = SeenTerrain.class.getDeclaredField("sweptAt");
		sweptAt.setAccessible(true);
		Map<ServerPlayer, Object> savedPlayers = new IdentityHashMap<>(seenPlayers);
		long savedSweptAt = sweptAt.getLong(null);
		seenPlayers.clear();
		var bare = SpawnerHoldTickVerification.bindBareItems();
		try {
			everyWay(SpawnerBoxVerification::verifyPeeksAndHides);
			everyWay(SpawnerBoxVerification::verifyChargedBlazeWithoutShield);
			everyWay(SpawnerBoxVerification::verifyChargedBlazeWithShield);
			everyWay(SpawnerBoxVerification::verifyFetchesARodAndComesHome);
			everyWay(SpawnerBoxVerification::verifyFindsTheWayBack);
			// One way along each axis: the scenes above go all four ways.
			for (Direction door : List.of(Direction.EAST, Direction.NORTH)) {
				play((way, straight) -> verifyWhichRodsAreWorthIt(way), door, null);
				play((way, straight) -> verifyBlazeAtTheDoor(way), door, null);
				play((way, straight) -> verifyWhichBlazeItHits(way), door, null);
				play((way, straight) -> verifyTurnsBackForABlaze(way), door, null);
			}
			play((way, straight) -> verifyGivesUpARodItCannotReach(way), Direction.WEST, null);
			play((way, straight) -> verifyGivesUpAPeekItCannotReach(way), Direction.EAST, null);
		} finally {
			seenPlayers.clear();
			seenPlayers.putAll(savedPlayers);
			sweptAt.setLong(null, savedSweptAt);
			SpawnerHoldTickVerification.unbind(bare);
		}
		if (!WRONG.isEmpty()) throw new AssertionError(WRONG.size() + " scenes went wrong: " + String.join(" | ", WRONG));
		return assertions;
	}

	private static void play(Scene scene, Direction door, Direction mouth) throws Exception {
		try {
			scene.play(door, mouth);
		} catch (AssertionError wrong) {
			WRONG.add(wrong.getMessage());
		} catch (RuntimeException broke) {
			WRONG.add("door " + door + ", mouth " + mouth + ": " + broke + " at " + List.of(broke.getStackTrace()).subList(0, Math.min(6, broke.getStackTrace().length)));
		}
	}

	private static void everyWay(Scene scene) throws Exception {
		for (Direction door : Direction.Plane.HORIZONTAL) {
			play(scene, door, null);
			play(scene, door, door.getClockWise());
			play(scene, door, door.getCounterClockWise());
		}
	}

	/** Nothing about: out to the doorway, a short look at the spawner, back behind the wall for a while, and again. */
	private static void verifyPeeksAndHides(Direction door, Direction mouth) throws Exception {
		try (Room room = new Room(door, mouth)) {
			int looks = 0, away = 0, there = 0;
			boolean looking = false, hidden = false;
			for (int tick = 0; tick < 400; tick++) {
				Vec3 at = room.player.position();
				room.tick();
				check(room.atHome(), "peeks from under its roof: " + room);
				check(!room.keys().use(), "no shield without a shot: " + room);
				boolean sees = room.looksAt(room.spawnerView());
				if (sees && !looking) {
					if (looks > 0) check(away >= 10 && away <= 16 && hidden, "a rest behind the wall between two looks: " + away + " ticks, " + room);
					looks++;
					there = 0;
				}
				if (sees && at.distanceTo(room.threshold()) < 0.17D) there++;
				if (!sees) {
					check(room.looksAt(room.doorView()), "it watches the doorway while it hides: " + room);
					if (looking) {
						check(there >= 4 && there <= 8, "a short look from the threshold: " + there + " ticks, " + room);
						away = 0;
						hidden = false;
					}
					away++;
					hidden |= room.player.position().distanceTo(room.hide()) < 0.17D;
				}
				looking = sees;
			}
			check(looks >= 10, "it keeps looking: " + looks + ", " + room);
			int told = Integer.parseInt(room.box.facts().split(" ")[0]);
			check(told == looks || told == looks - 1, "it tells of " + looks + " looks: " + room.box.facts());
		}
	}

	/** Without a shield a blaze about to shoot sends it behind the wall until that is over. */
	private static void verifyChargedBlazeWithoutShield(Direction door, Direction mouth) throws Exception {
		try (Room room = new Room(door, mouth)) {
			for (int tick = 0; tick < 60 && room.player.position().distanceTo(room.threshold()) > 0.17D; tick++) room.tick();
			FixtureBlaze blaze = room.blaze(room.out(8.0D), true);
			for (int tick = 0; tick < 14; tick++) room.tick();
			for (int tick = 0; tick < 60; tick++) {
				room.tick();
				check(room.player.position().distanceTo(room.hide()) < 0.4D, "it stays behind the wall: " + room);
				check(room.looksAt(blaze.getEyePosition()), "it keeps its eyes on the blaze: " + room);
			}
			check(room.box.facts().contains(" 1 retreats"), "one retreat: " + room.box.facts());
			blaze.burning = false;
			boolean out = false;
			for (int tick = 0; tick < 40; tick++) {
				room.tick();
				out |= room.player.position().distanceTo(room.threshold()) < 0.17D;
			}
			check(out, "it looks again once the blaze is done: " + room);
		}
	}

	/** With a shield it may look at a blaze that has only begun to charge, never when the shots are near. */
	private static void verifyChargedBlazeWithShield(Direction door, Direction mouth) throws Exception {
		try (Room room = new Room(door, mouth)) {
			room.shield();
			FixtureBlaze blaze = room.blaze(room.out(8.0D), true);
			boolean out = false;
			for (int tick = 0; tick < 36; tick++) {
				room.tick();
				out |= room.player.position().distanceTo(room.threshold()) < 0.17D;
				check(room.looksAt(blaze.getEyePosition()), "it faces the charging blaze: " + room);
			}
			check(out, "a blaze that has just begun does not keep it from looking: " + room);
			for (int tick = 0; tick < 14; tick++) room.tick();
			for (int tick = 0; tick < 40; tick++) {
				room.tick();
				check(room.player.position().distanceTo(room.hide()) < 0.4D, "behind the wall when the shots are due: " + room);
			}
		}
	}

	/** A rod on the floor outside: it walks there, takes it, and is home again. */
	private static void verifyFetchesARodAndComesHome(Direction door, Direction mouth) throws Exception {
		for (int side = -1; side <= 1; side++) try (Room room = new Room(door, mouth)) {
			FixtureDrop rod = room.rod(room.out(mouth == null ? 2.6D : 2.2D).add(Vec3.atLowerCornerOf(room.outward().getClockWise().getUnitVec3i()).scale(side)));
			int taken = -1, home = -1;
			for (int tick = 0; tick < 200 && home < 0; tick++) {
				room.tick();
				if (taken < 0 && room.player.getBoundingBox().inflate(1.0D, 0.5D, 1.0D).intersects(rod.getBoundingBox())) {
					taken = tick;
					rod.gone = true;
				}
				if (taken >= 0 && tick > taken && !room.box.pickingUp() && room.player.blockPosition().equals(CELL)) home = tick;
				check(!room.keys().use(), "no shield to raise: " + room);
			}
			check(taken >= 0 && taken < 60, "the rod " + side + " to the side is fetched: " + taken + ", " + room);
			check(home >= 0 && home < taken + 60, "and it is home again: " + home + ", " + room);
			check(room.box.facts().contains(" 1 short rod pickup attempts"), "one trip: " + room.box.facts());
			for (int tick = 0; tick < 60; tick++) {
				room.tick();
				check(room.atHome(), "it stays home with no rod left: " + room);
			}
		}
	}

	/** Which rods it leaves the box for. */
	private static void verifyWhichRodsAreWorthIt(Direction door) throws Exception {
		rod("four blocks off", door, true, room -> room.rod(room.out(3.0D)));
		rod("six blocks off", door, false, room -> room.rod(room.out(5.2D)));
		rod("six blocks off with a shield", door, true, room -> { room.shield(); room.rod(room.out(5.2D)); });
		rod("eight blocks off with a shield", door, false, room -> { room.shield(); room.rod(room.out(7.4D)); });
		rod("still falling", door, false, room -> room.rod(room.out(3.0D)).falling = true);
		rod("something else", door, false, room -> room.rod(room.out(3.0D)).stack = new ItemStack(Items.GOLD_NUGGET));
		rod("told not to", door, false, room -> { room.rod(room.out(3.0D)); room.mayCollect = false; });
		rod("no room for it", door, false, room -> {
			room.rod(room.out(3.0D));
			for (int slot = 1; slot < 36; slot++) room.player.getInventory().setItem(slot, new ItemStack(Items.NETHERRACK, 64));
		});
		rod("someone else's", door, false, room -> { room.rod(room.out(3.0D)); room.mayTake = false; });
		rod("a blaze beside it", door, false, room -> { room.rod(room.out(3.6D)); room.blaze(room.out(4.8D), false); });
		rod("a blaze well away", door, true, room -> { room.rod(room.out(3.0D)); room.blaze(room.out(9.0D), false); });
		rod("a wither skeleton near it", door, false, room -> { room.rod(room.out(3.0D)); room.other(room.out(12.0D), McEntityTypes.WITHER_SKELETON); });
		rod("a wither skeleton far off", door, true, room -> { room.rod(room.out(3.0D)); room.other(room.out(14.5D), McEntityTypes.WITHER_SKELETON); });
		rod("across a gap", door, false, room -> {
			room.rod(room.out(3.0D));
			for (int side = -9; side <= 9; side++) room.set(CELL.relative(door, 3).relative(door.getClockWise(), side).below(), false);
		});
		rod("along a ledge", door, false, room -> {
			room.rod(room.out(3.0D));
			for (int ahead = 2; ahead <= 9; ahead++) for (int side = 1; side <= 9; side++) room.set(CELL.relative(door, ahead).relative(door.getClockWise(), side).below(), false);
		});
		rod("along a ledge with a rail", door, true, room -> {
			room.rod(room.out(3.0D));
			for (int ahead = 2; ahead <= 9; ahead++) for (int side = 1; side <= 9; side++) {
				BlockPos at = CELL.relative(door, ahead).relative(door.getClockWise(), side);
				room.set(at.below(), false);
				if (side == 1) room.set(at, true);
			}
		});
	}

	private interface Setting {
		void put(Room room) throws Exception;
	}

	private static void rod(String told, Direction door, boolean worthIt, Setting setting) throws Exception {
		try (Room room = new Room(door, null)) {
			setting.put(room);
			boolean went = false;
			for (int tick = 0; tick < 50; tick++) {
				room.tick();
				went |= !room.atHome();
			}
			check(went == worthIt, "a rod, " + told + ": " + (worthIt ? "worth the trip" : "left lying") + ", " + room);
		}
	}

	/** A blaze in reach is hit from inside, and no rod matters until it is dead. */
	private static void verifyBlazeAtTheDoor(Direction door) throws Exception {
		try (Room room = new Room(door, null)) {
			room.rod(room.out(3.0D));
			FixtureBlaze blaze = room.blaze(room.out(0.6D), false);
			for (int tick = 0; tick < 30; tick++) {
				room.tick();
				check(room.atHome(), "it stays in its box: " + room);
				Vec3 eye = room.eye;
				check(blaze.getBoundingBox().inflate(0.01D).clip(eye, eye.add(room.look().scale(4.0D))).isPresent(), "it looks at the blaze: " + room);
			}
			check(room.box.swings() >= 25, "it hits the blaze at its door: " + room.box.facts());
			check(blaze.hits == room.box.swings() && room.body().armSwings() == blaze.hits, "every swing it tells of lands: " + blaze.hits + ", " + room.box.facts());
			room.mayFight = false;
			int before = room.box.swings();
			for (int tick = 0; tick < 5; tick++) room.tick();
			check(room.box.swings() == before, "not one it may not touch: " + room.box.facts());
		}
	}

	/** Told of one blaze it hits that one and any that is after it; a dead one counts as a kill and is let be. */
	private static void verifyWhichBlazeItHits(Direction door) throws Exception {
		blazeAtTheDoor("nobody named", door, true, false, false);
		blazeAtTheDoor("another one named, and it wants nothing", door, false, true, false);
		blazeAtTheDoor("another one named, but it is after the body", door, true, true, true);
		try (Room room = new Room(door, null)) {
			FixtureBlaze blaze = room.blaze(room.out(0.6D), false);
			blaze.target = null;
			blaze.lives = 3;
			room.named = blaze;
			for (int tick = 0; tick < 20; tick++) room.tick();
			check(blaze.hits == 3 && room.box.facts().contains(" 3 sword swings, 1 blaze kills"), "three hits and it is dead: " + blaze.hits + ", " + room.box.facts());
		}
	}

	private static void blazeAtTheDoor(String told, Direction door, boolean hit, boolean otherNamed, boolean after) throws Exception {
		try (Room room = new Room(door, null)) {
			FixtureBlaze blaze = room.blaze(room.out(0.6D), false);
			if (!after) blaze.target = null;
			if (otherNamed) room.named = room.blaze(room.out(9.0D), false);
			for (int tick = 0; tick < 20; tick++) room.tick();
			check(blaze.hits > 10 == hit && (hit || blaze.hits == 0), "a blaze at the door, " + told + ": " + blaze.hits + " hits, " + room);
		}
	}

	/** A trip that gets nowhere is given up, a longer one later, and tried again after a rest. */
	private static void verifyGivesUpARodItCannotReach(Direction door) throws Exception {
		for (boolean far : new boolean[] {false, true}) try (Room room = new Room(door, null)) {
			if (far) room.shield();
			room.rod(room.out(far ? 5.2D : 3.0D));
			room.stuck = true;
			int trip = 0, rest = 0;
			for (int tick = 0; tick < 10 && !room.box.pickingUp(); tick++) room.tick();
			for (; trip < 400 && room.box.pickingUp(); trip++) room.tick();
			check(far ? trip >= 180 && trip <= 200 : trip >= 140 && trip <= 160, "a trip that gets nowhere is given up: " + trip + " ticks, " + room);
			if (far) continue;
			for (; rest < 100 && !room.box.pickingUp(); rest++) room.tick();
			check(rest >= 10 && rest <= 14, "and tried again after a rest: " + rest + " ticks, " + room);
		}
	}

	/** On the way to a rod, a blaze that comes close sends it home without the rod. */
	private static void verifyTurnsBackForABlaze(Direction door) throws Exception {
		try (Room room = new Room(door, null)) {
			room.rod(room.out(3.8D));
			for (int tick = 0; tick < 40 && room.atHome(); tick++) room.tick();
			check(!room.atHome() && room.box.pickingUp(), "it is on its way to the rod: " + room);
			room.blaze(room.out(5.0D), false);
			for (int tick = 0; tick < 30; tick++) room.tick();
			check(room.player.blockPosition().equals(CELL) && !room.box.pickingUp(), "a blaze by the rod sends it home: " + room);
			for (int tick = 0; tick < 30; tick++) {
				room.tick();
				check(room.atHome(), "and it stays there: " + room);
			}
		}
	}

	/** From outside it walks back round a wall into its cell; walled in, it says so and lets go of the keys. */
	private static void verifyFindsTheWayBack(Direction door, Direction mouth) throws Exception {
		for (int side = -2; side <= 2; side++) try (Room room = new Room(door, mouth)) {
			Direction outward = room.outward();
			// Round the far corner is more floor than the box looks over: there the ordinary walk takes it home.
			if (mouth != null && (side == 2 ? outward.getClockWise() : side == -2 ? outward.getCounterClockWise() : door) != door) continue;
			BlockPos front = CELL.relative(door).relative(outward, 2);
			for (int up = 0; up < 2; up++) room.set(front.above(up), true);
			BlockPos start = CELL.relative(door).relative(outward, 3).relative(outward.getClockWise(), side);
			room.fixture.move(Vec3.atBottomCenterOf(start));
			for (int tick = 0; tick < 80 && !room.player.blockPosition().equals(CELL); tick++) check(room.step(true), "there is a way back: " + room);
			check(room.player.blockPosition().equals(CELL), "it is back in its cell from " + start + ": " + room);
		}
		try (Room room = new Room(door, mouth)) {
			BlockPos start = CELL.relative(door).relative(room.outward(), 3);
			room.fixture.move(Vec3.atBottomCenterOf(start));
			check(room.step(true) && room.keys() != null, "the way is clear at first: " + room);
			room.fixture.move(Vec3.atBottomCenterOf(start));
			for (Direction side : Direction.Plane.HORIZONTAL) for (int up = 0; up < 2; up++) room.set(start.relative(side).above(up), true);
			check(!room.step(true) && room.keys() == null, "no way back is said, and the keys are let go: " + room);
		}
	}

	/** A body that cannot get to its doorway does not try for ever. */
	private static void verifyGivesUpAPeekItCannotReach(Direction door) throws Exception {
		try (Room room = new Room(door, null)) {
			room.stuck = true;
			int longest = 0, run = 0;
			for (int tick = 0; tick < 150; tick++) {
				room.tick();
				run = room.looksAt(room.spawnerView()) ? run + 1 : 0;
				longest = Math.max(longest, run);
			}
			check(longest >= 40 && longest <= 56, "a look it cannot get to is given up: " + longest + " ticks");
		}
	}

	private static final class Room implements AutoCloseable {
		final EndermanHuntTickVerification.Fixture fixture = EndermanHuntTickVerification.Fixture.create();
		final ServerPlayer player = fixture.player;
		final SpawnerKillBox box = new SpawnerKillBox();
		final Map<UUID, Long> charged = new HashMap<>();
		final Item rodItem = Items.BLAZE_ROD;
		final Direction door, mouth;
		final BlockPos spawner;
		boolean mayCollect = true, mayTake = true, mayFight = true, stuck, taught;
		LivingEntity named;
		Vec3 eye;

		Room(Direction door, Direction mouth) throws Exception {
			// A body of its own: what a body remembers is kept by its id, and one room's rods are not the next one's.
			player.setId(20_000 + bodies++);
			this.door = door;
			this.mouth = mouth;
			this.spawner = CELL.relative(door).relative(outward(), 5).above();
			for (BlockPos at : ServerSpawnerHoldController.shelterCells(CELL, door)) set(at, true);
			if (mouth != null) for (var wall : ServerShelterController.turnWalls(CELL.relative(door), door, mouth)) set(wall.at(), true);
			fixture.move(Vec3.atBottomCenterOf(CELL));
			eye = player.getEyePosition();
			body().onHit(target -> ((FixtureBlaze) target).hit());
		}

		EndermanHuntTickVerification.ForestBody body() {
			return (EndermanHuntTickVerification.ForestBody) player;
		}

		Direction outward() {
			return mouth == null ? door : mouth;
		}

		/** This far out of the doorway's middle. */
		Vec3 out(double blocks) {
			return Vec3.atBottomCenterOf(CELL.relative(door)).add(Vec3.atLowerCornerOf(outward().getUnitVec3i()).scale(blocks));
		}

		/** Where it looks out from: in the doorway, almost at its edge. */
		Vec3 threshold() {
			return out(0.29D);
		}

		/** Its back against the wall away from the doorway. */
		Vec3 hide() {
			return Vec3.atBottomCenterOf(CELL).add(Vec3.atLowerCornerOf(door.getUnitVec3i()).scale(-0.2D));
		}

		Vec3 spawnerView() {
			return new Vec3(spawner.getX() + 0.5D, spawner.getY() + 1.3D, spawner.getZ() + 0.5D);
		}

		Vec3 doorView() {
			return out(3.0D).add(0.0D, 1.4D, 0.0D);
		}

		boolean atHome() {
			return player.blockPosition().equals(CELL) || player.blockPosition().equals(CELL.relative(door));
		}

		void set(BlockPos at, boolean solid) {
			fixture.level.blocks.put(at.immutable(), (solid ? Blocks.COBBLESTONE : Blocks.AIR).defaultBlockState());
			taught = false;
		}

		void shield() {
			player.getInventory().setItem(Inventory.SLOT_OFFHAND, new ItemStack(Items.SHIELD));
		}

		<T extends Entity> T add(Class<T> type, Vec3 at, double width, double height) throws Exception {
			T entity = type.cast(fixture.unsafe.allocateInstance(type));
			entity.setId(4000 + fixture.level.entities.size());
			EndermanHuntTickVerification.set(fixture.unsafe, entity, Entity.class, "uuid", UUID.randomUUID());
			EndermanHuntTickVerification.set(fixture.unsafe, entity, Entity.class, "level", fixture.level);
			EndermanHuntTickVerification.place(fixture.unsafe, entity, at, width, height);
			fixture.level.entities.add(entity);
			return entity;
		}

		FixtureBlaze blaze(Vec3 at, boolean burning) throws Exception {
			FixtureBlaze blaze = other(at, McEntityTypes.BLAZE);
			blaze.burning = burning;
			blaze.lives = 1_000;
			blaze.target = player;
			if (burning) charged.put(blaze.getUUID(), fixture.level.time);
			return blaze;
		}

		/** A mob of this kind that wants nothing of the body (a blaze by class, which is all the level looks at). */
		FixtureBlaze other(Vec3 at, net.minecraft.world.entity.EntityType<?> type) throws Exception {
			FixtureBlaze mob = add(FixtureBlaze.class, at, 0.6D, 1.8D);
			mob.fixtureLevel = fixture.level;
			EndermanHuntTickVerification.set(fixture.unsafe, mob, Entity.class, "type", type);
			EndermanHuntTickVerification.set(fixture.unsafe, mob, LivingEntity.class, "activeEffects", new HashMap<>());
			EndermanHuntTickVerification.set(fixture.unsafe, mob, LivingEntity.class, "equipment", new EntityEquipment());
			EndermanHuntTickVerification.set(fixture.unsafe, mob, LivingEntity.class, "attributes", new AttributeMap(Blaze.createAttributes().build()));
			fixture.unsafe.putFloat(mob, fixture.unsafe.objectFieldOffset(Entity.class.getDeclaredField("eyeHeight")), 1.53F);
			EndermanHuntTickVerification.health(fixture.unsafe, mob, 20.0F);
			return mob;
		}

		/** A blaze rod on the floor that the body saw fall. */
		FixtureDrop rod(Vec3 at) throws Exception {
			FixtureDrop drop = add(FixtureDrop.class, at, 0.25D, 0.25D);
			drop.fixtureLevel = fixture.level;
			drop.stack = new ItemStack(rodItem);
			ObservedDrops.remember(player, drop);
			return drop;
		}

		AgentInputState keys() {
			return AgentInputRuntime.controller(player).currentState(AgentInputRuntime.requireAgentId(player)).orElse(null);
		}

		Vec3 look() {
			double yaw = Math.toRadians(keys().yaw()), pitch = Math.toRadians(keys().pitch());
			return new Vec3(-Math.sin(yaw) * Math.cos(pitch), -Math.sin(pitch), Math.cos(yaw) * Math.cos(pitch));
		}

		/** Whether the line it looks along, from where its eyes were, passes through this point. */
		boolean looksAt(Vec3 point) {
			Vec3 to = point.subtract(eye);
			return to.subtract(look().scale(to.length())).length() < 0.05D;
		}

		void tick() throws Exception {
			check(step(false), "the box goes on: " + this);
		}

		/** One tick of the box, or of the way back to it, and the step its keys make. */
		boolean step(boolean back) throws Exception {
			if (!taught) {
				SeenTerrain.of(player);
				Object state = EndermanHuntTickVerification.seenTerrainPlayers().get(player);
				Field memory = state.getClass().getDeclaredField("memory");
				memory.setAccessible(true);
				SeenTerrainLessons.teach(memory.get(state), BlockPos.betweenClosed(CELL.offset(-10, -1, -10), CELL.offset(10, 3, 10)), fixture.level::getBlockState, fixture.level.time);
				taught = true;
			}
			fixture.level.time++;
			eye = player.getEyePosition();
			boolean goes = back ? box.retreat(player, CELL, door, mouth)
					: box.tick(player, CELL, door, mouth, spawner, named, rodItem, mayCollect, policy(), charged);
			AgentInputState keys = keys();
			if (keys == null) return goes;
			player.setYRot(keys.yaw());
			player.setXRot(keys.pitch());
			player.setYHeadRot(keys.yaw());
			double yaw = Math.toRadians(keys.yaw()), ahead = keys.forward(), left = keys.strafe(), push = Math.max(1.0D, Math.hypot(ahead, left));
			if (!stuck) {
				slide((left * Math.cos(yaw) - ahead * Math.sin(yaw)) / push * WALK, 0.0D);
				slide(0.0D, (ahead * Math.cos(yaw) + left * Math.sin(yaw)) / push * WALK);
			}
			BlockPos below = player.blockPosition().below();
			check(!fixture.level.getBlockState(below).isAir(), "it stays on the floor: " + this);
			return goes;
		}

		/** As far that way as the walls let a body go. */
		private void slide(double dx, double dz) {
			for (int part = 20; part > 0; part--) {
				Vec3 to = player.position().add(dx * part / 20.0D, 0.0D, dz * part / 20.0D);
				AABB body = new AABB(to.x - 0.3D, to.y, to.z - 0.3D, to.x + 0.3D, to.y + 1.8D, to.z + 0.3D).deflate(1.0E-6D);
				boolean free = true;
				for (BlockPos at : BlockPos.betweenClosed(BlockPos.containing(body.minX, body.minY, body.minZ), BlockPos.containing(body.maxX, body.maxY, body.maxZ)))
					free &= fixture.level.getBlockState(at).isAir();
				if (free) {
					float yaw = player.getYRot(), pitch = player.getXRot();
					fixture.move(to);
					player.setYRot(yaw);
					player.setXRot(pitch);
					return;
				}
			}
		}

		private ServerProtectionPolicy policy() {
			return new ServerProtectionPolicy() {
				@Override public boolean mayModifyBlock(ServerPlayer agent, net.minecraft.server.level.ServerLevel level, BlockPos position) { return false; }
				@Override public boolean mayInteractWithEntity(ServerPlayer agent, Entity entity) { return mayFight; }
				@Override public boolean mayTakeEntity(ServerPlayer agent, Entity entity) { return mayTake; }
			};
		}

		@Override public String toString() {
			AgentInputState keys = keys();
			return "door " + door + ", mouth " + mouth + ", body " + player.position().subtract(Vec3.atBottomCenterOf(CELL)) + " from its cell, "
					+ (keys == null ? "no keys" : "keys " + keys.forward() + " " + keys.strafe() + " looking " + keys.yaw() + " " + keys.pitch()) + "; " + box.facts();
		}

		@Override public void close() throws Exception {
			fixture.close();
		}
	}

	private static final class FixtureBlaze extends Blaze {
		private EndermanHuntTickVerification.ForestLevel fixtureLevel;
		private LivingEntity target;
		private boolean burning;
		private int lives, hits;

		private void hit() {
			hits++;
			lives--;
		}

		private FixtureBlaze() {
			super(null, null);
		}

		@Override public Level level() { return fixtureLevel; }
		@Override public boolean isAlive() { return true; }
		@Override public boolean isDeadOrDying() { return lives <= 0; }
		@Override public boolean isOnFire() { return burning; }
		@Override public boolean isInvisibleTo(Player observer) { return false; }
		@Override public boolean hasLineOfSight(Entity entity) { return true; }
		@Override public LivingEntity getTarget() { return target; }
	}

	private static final class FixtureDrop extends ItemEntity {
		private EndermanHuntTickVerification.ForestLevel fixtureLevel;
		private ItemStack stack;
		private boolean falling, gone;

		private FixtureDrop() {
			super(null, null);
		}

		@Override public Level level() { return fixtureLevel; }
		@Override public ItemStack getItem() { return stack; }
		@Override public boolean isAlive() { return !gone; }
		@Override public boolean onGround() { return !falling; }
		@Override public boolean isInvisibleTo(Player observer) { return false; }
	}

	private static void check(boolean condition, String label) {
		if (!condition) throw new AssertionError(label);
		assertions++;
	}
}
