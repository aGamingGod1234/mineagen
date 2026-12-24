package dev.agaminggod.mineagen.server.runtime.controller;

import com.google.gson.JsonObject;
import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import dev.agaminggod.mineagen.server.runtime.ServerProtectionPolicy;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputRuntime;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import dev.agaminggod.mineagen.server.runtime.input.InputLease;
import dev.agaminggod.mineagen.server.runtime.input.InputOwner;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

/**
 * Ticks the real {@link ServerSpawnerHoldController} on {@link EndermanHuntTickVerification}'s level and body. Its breaks
 * are scripted ones that hold the attack key through the real input leases, as build_shelter's do, until the block is
 * gone and they are ticked again, or they are cancelled.
 */
public final class SpawnerHoldTickVerification {
	private static int assertions;
	private static final BlockPos SPAWNER = new BlockPos(0, 65, 0);
	private static final String OWN_SHELTER = "mineagen.fight.ownShelter";
	/** The shelter in these rooms: its cell, the doorway west of it, the way out south round the corner, and a spot outside. */
	private static final BlockPos CELL = new BlockPos(4, 64, 0), DOORWAY = new BlockPos(3, 64, 0), TURN = new BlockPos(3, 64, 1), OUTSIDE = new BlockPos(3, 64, 3);
	private static final String HOME = "going back to its own shelter at " + CELL.toShortString();

	private SpawnerHoldTickVerification() {
	}

	public static void main(String[] arguments) throws Exception {
		System.out.println("PASS: " + verify() + " spawner hold tick assertions");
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
		String savedSwitch = System.getProperty(OWN_SHELTER);
		seenPlayers.clear();
		List<net.minecraft.core.Holder.Reference<net.minecraft.world.item.Item>> bare = bindBareItems();
		try {
			verifyPocketLetsTheAttackKeyGo();
			System.setProperty(OWN_SHELTER, "true");
			verifyBlockInItsCellIsMinedFirst();
			verifyInterruptedClearingIsTriedAgain();
			verifyClearingItsCellIsTriedFourTimes();
			verifyOnlyAnInterruptedBreakIsTriedAgain();
			verifyDangerBetweenTwoTriesEndsThem();
			verifyAnOrdinarySiteGetsOneGo();
			verifyBlockPutInItsCellDuringTheHold();
			verifyWayOutBreakEndsWhenSomethingElseTakesOver();
			verifyWayOutIsTriedThreeTimes();
			verifyWalksUpToABlockOutOfSight();
			verifyRefusalNamesItsReason();
			verifyUsedUpAfterADeath();
			verifyEmergencyWallInDoesNotReplaceIt();
			verifyHealsOnTheWayAndGoesOnHome();
			verifyHurtInItsOwnCellOpensItsOwnDoorway();
			verifyDropsInOverTheBlockInItsDoorway();
			verifyKnockedUpDoesNotPickAnotherSite();
			System.setProperty(OWN_SHELTER, "false");
			verifySwitchOff();
			verifyDigsNoWayOutThroughItsOwnShelter();
			verifyStillDigsOutOfARealPocket();
			verifyStillOpensItsOwnDoorway();
			verifyAdoptsNoCellThroughItsOwnShelter();
			verifyAnOrdinarySiteGetsOneGo();
		} finally {
			if (savedSwitch == null) System.clearProperty(OWN_SHELTER);
			else System.setProperty(OWN_SHELTER, savedSwitch);
			seenPlayers.clear();
			seenPlayers.putAll(savedPlayers);
			sweptAt.setLong(null, savedSweptAt);
			for (var holder : bare) field(net.minecraft.core.Holder.Reference.class, "components").set(holder, null);
		}
		return assertions;
	}

	/** Unit bootstrap leaves item components unbound; plain stacks of 64 do here. Returned for unbinding. */
	private static List<net.minecraft.core.Holder.Reference<net.minecraft.world.item.Item>> bindBareItems() {
		List<net.minecraft.core.Holder.Reference<net.minecraft.world.item.Item>> bare = new ArrayList<>();
		for (var item : net.minecraft.core.registries.BuiltInRegistries.ITEM) {
			var holder = item.builtInRegistryHolder();
			if (holder.areComponentsBound()) continue;
			holder.bindComponents(net.minecraft.core.component.DataComponentMap.builder()
					.set(net.minecraft.core.component.DataComponents.MAX_STACK_SIZE, 64).build());
			bare.add(holder);
		}
		return bare;
	}

	/** Breaking out of a pocket: a block gone before its break reports it ends that break, at the last block and between two. */
	private static void verifyPocketLetsTheAttackKeyGo() throws Exception {
		BlockPos low = new BlockPos(3, 64, 0), high = low.above();
		try (Room room = new Room(new BlockPos(4, 64, 0))) {
			ServerSpawnerHoldController hold = room.unboxing(low);
			room.until(hold, () -> !room.breaks.isEmpty(), 40);
			check(room.attacking(), "the block is being mined");
			room.set(low, Blocks.AIR);
			room.tick(hold);
			check(!room.attacking(), "with the last block gone the attack key is let go");
		}
		try (Room room = new Room(new BlockPos(4, 64, 0))) {
			ServerSpawnerHoldController hold = room.unboxing(high, low);
			room.until(hold, () -> !room.breaks.isEmpty(), 40);
			check(room.breaks.get(0).at.equals(high), "the upper block is mined first");
			room.set(high, Blocks.AIR);
			room.until(hold, () -> room.breaks.size() == 2, 40);
			check(room.breaks.size() == 2 && room.breaks.get(1).at.equals(low), "the lower block gets a break of its own: " + room.breaks.size());
		}
	}

	/** A block in the cell's head space, the body in the doorway: mined first, then the hold goes on in the same cell. */
	private static void verifyBlockInItsCellIsMinedFirst() throws Exception {
		try (Room room = new Room(CELL)) {
			room.usedShelter();
			room.set(CELL.above(), Blocks.COBBLESTONE);
			room.stand(DOORWAY);
			ServerSpawnerHoldController hold = room.order();
			room.until(hold, () -> !room.breaks.isEmpty(), 60);
			check(!room.breaks.isEmpty() && room.breaks.get(0).at.equals(CELL.above()), "the block in its cell is mined: " + room.mined());
			room.set(CELL.above(), Blocks.AIR);
			room.tick(hold);
			check(!room.attacking(), "with the cell clear the attack key is let go");
			room.tick(hold);
			room.stand(CELL);
			room.until(hold, () -> room.holding(hold), 60);
			check(room.holding(hold) && CELL.equals(get(hold, "cell")), "it holds in its own cell again: " + room.facts(hold));
		}
	}

	/** A fireball turns the body off the block it is mining in its cell: key up, a short wait, then the same block again. */
	private static void verifyInterruptedClearingIsTriedAgain() throws Exception {
		for (boolean refused : new boolean[] {false, true}) for (String code : List.of("TARGET_NOT_VISIBLE", "AIM_NOT_REACHED", "TARGET_NOT_STARTED", "TARGET_CHANGED", "TARGET_TOO_FAR"))
			try (Room room = new Room(CELL)) {
				ServerSpawnerHoldController hold = room.blockedInside();
				room.failCode = code;
				room.failRefuses = refused;
				room.failsLeft = 1;
				room.until(hold, () -> room.failsLeft == 0, 60);
				check(room.breaks.size() == 1, code + ": the first break fails: " + room.mined());
				check(!room.attacking() && get(hold, "work") == null, code + ": the attack key is let go with it");
				for (int i = 0; i < 9; i++) room.tick(hold);
				check(room.breaks.size() == 1 && !room.attacking(), code + ": it waits for the shot to pass: " + room.mined());
				room.until(hold, () -> room.breaks.size() > 1, 60);
				check(room.mined().equals(List.of(CELL.above(), CELL.above())), code + (refused ? " (refused)" : "") + ": the same block is mined again: " + room.mined() + room.facts(hold));
				room.set(CELL.above(), Blocks.AIR);
				room.tick(hold);
				room.tick(hold);
				check(!room.attacking(), code + ": cell clear, key up");
				room.stand(CELL);
				room.until(hold, () -> room.holding(hold), 60);
				check(room.holding(hold) && CELL.equals(get(hold, "cell")) && room.facts(hold).contains("back in it"), code + ": it holds in its own cell: " + room.facts(hold));
				check(room.facts(hold).contains("broken off by " + code + " (1)"), code + ": the end message says it tried again: " + room.facts(hold));
			}
	}

	/** Every go is broken off: four goes at each block, then its shelter is left for good and the search goes on elsewhere. */
	private static void verifyClearingItsCellIsTriedFourTimes() throws Exception {
		try (Room room = new Room(CELL)) {
			ServerSpawnerHoldController hold = room.blockedInside();
			room.failCode = "TARGET_NOT_VISIBLE";
			room.failsLeft = 1_000;
			for (int i = 0; i < 400; i++) room.tick(hold);
			check(room.mined().stream().filter(CELL.above()::equals).count() == 4L, "four goes: " + room.mined());
			check(room.facts(hold).contains("could not get back in: carve TARGET_NOT_VISIBLE") && !room.attacking(), "then it is left, key up: " + room.facts(hold));
			check(((List<?>) get(hold, "triedSites")).contains(CELL), "and not picked again by the ordinary search");
		}
		try (Room room = new Room(CELL)) {
			room.usedShelter();
			room.set(CELL.above(), Blocks.COBBLESTONE);
			room.set(CELL, Blocks.COBBLESTONE);
			room.stand(DOORWAY);
			ServerSpawnerHoldController hold = room.order();
			room.until(hold, () -> !room.breaks.isEmpty(), 60);
			room.set(CELL.above(), Blocks.AIR);
			room.tick(hold);
			room.failCode = "TARGET_NOT_VISIBLE";
			room.failsLeft = 1_000;
			for (int i = 0; i < 400; i++) room.tick(hold);
			check(room.mined().stream().filter(CELL::equals).count() == 4L, "four goes at the lower block too: " + room.mined());
		}
	}

	/** A break that ends for any other reason is not a hit in the way: one go, as before. */
	private static void verifyOnlyAnInterruptedBreakIsTriedAgain() throws Exception {
		for (boolean refused : new boolean[] {false, true}) for (String code : List.of("BREAK_FAILED", "ACTION_TIMED_OUT", "PROTECTION_DENIED", "LAVA_BEHIND", "GAME_MODE_RESTRICTED"))
			try (Room room = new Room(CELL)) {
				ServerSpawnerHoldController hold = room.blockedInside();
				room.failCode = code;
				room.failRefuses = refused;
				room.failsLeft = 1;
				for (int i = 0; i < 200; i++) room.tick(hold);
				check(room.mined().stream().filter(CELL.above()::equals).count() == 1L && room.facts(hold).contains("could not get back in: carve " + code),
						code + ": one go: " + room.mined() + room.facts(hold));
			}
	}

	/** After a hit everything is looked at again: what has turned dangerous or is not its to mine gets no second go. */
	private static void verifyDangerBetweenTwoTriesEndsThem() throws Exception {
		Map<String, Interrupt> dangers = new java.util.LinkedHashMap<>();
		dangers.put("lava or water at " + CELL.toShortString(), (room, hold) -> room.set(CELL, Blocks.LAVA));
		dangers.put("no floor at " + DOORWAY.below().toShortString(), (room, hold) -> room.set(DOORWAY.below(), Blocks.AIR));
		dangers.put("a block that holds things at " + CELL.above().toShortString(), (room, hold) -> room.set(CELL.above(), Blocks.FURNACE));
		dangers.put("protected block at " + CELL.above().toShortString(), (room, hold) -> room.protectedBlocks = true);
		dangers.put("1 wall blocks missing, carries 0", (room, hold) -> {
			room.set(CELL.relative(Direction.EAST), Blocks.AIR);
			room.player.getInventory().setItem(2, net.minecraft.world.item.ItemStack.EMPTY);
		});
		dangers.put("more than 8 blocks away", (room, hold) -> room.stand(new BlockPos(-8, 64, 0)));
		dangers.put("low health", (room, hold) -> room.fixture.body.health(9.0F));
		dangers.put("the spawner gone", (room, hold) -> room.set(SPAWNER, Blocks.AIR));
		dangers.put("a death", (room, hold) -> room.fixture.body.health(0.0F));
		dangers.put("a cancel", (room, hold) -> hold.cancel(room.player));
		List<String> wrong = new ArrayList<>();
		for (var danger : dangers.entrySet()) try (Room room = new Room(CELL)) {
			ServerSpawnerHoldController hold = room.blockedInside();
			room.failCode = "TARGET_NOT_VISIBLE";
			room.failsLeft = 1;
			room.until(hold, () -> room.failsLeft == 0, 60);
			danger.getValue().run(room, hold);
			if (danger.getKey().equals("a cancel")) check(!room.attacking(), "cancelled between two tries, the key is up");
			else for (int i = 0; i < 40 && !room.holding(hold); i++) room.tick(hold);
			boolean named = List.of("low health", "the spawner gone", "a death", "a cancel").contains(danger.getKey()) || room.facts(hold).contains(danger.getKey());
			if (room.mined().stream().filter(CELL.above()::equals).count() != 1L || !named || room.attacking()) wrong.add(danger.getKey() + " -> " + room.mined() + room.facts(hold));
			if (danger.getKey().equals("low health")) check(room.holding(hold) && DOORWAY.equals(get(hold, "cell")), "hurt, it walls in to heal instead: " + get(hold, "phase") + " " + get(hold, "cell"));
		}
		check(wrong.isEmpty(), "none of these gets a second go: " + wrong);
	}

	/** A site it picks for a new shelter still gets one go at its deck wall, and counts as a failed site, whatever the switch. */
	@SuppressWarnings("unchecked")
	private static void verifyAnOrdinarySiteGetsOneGo() throws Exception {
		try (Room room = new Room(DOORWAY)) {
			ServerSpawnerHoldController hold = room.order();
			room.set(CELL.above(), Blocks.NETHER_BRICKS);
			SpawnerHoldTickVerification.set(hold, "cell", CELL);
			SpawnerHoldTickVerification.set(hold, "opening", Direction.WEST);
			SpawnerHoldTickVerification.set(hold, "phase", Enum.valueOf(phaseType(), "CARVE"));
			((List<Object>) get(hold, "triedSites")).add(CELL);
			((java.util.ArrayDeque<BlockPos>) get(hold, "recess")).add(CELL.above());
			room.failCode = "TARGET_NOT_VISIBLE";
			room.failsLeft = 1;
			room.until(hold, () -> room.failsLeft == 0, 60);
			check(get(hold, "sitesFailed").equals(1) && ((List<?>) get(hold, "triedSites")).contains(CELL) && !room.attacking(), "one failed site: " + room.facts(hold));
			for (int i = 0; i < 60; i++) room.tick(hold);
			check(!room.facts(hold).contains("own shelter") && room.mined().stream().filter(CELL.above()::equals).count() == 1L, "no second go at it: " + room.mined());
		}
	}

	/** The same block turns up during the hold: no standing in the doorway behind the shield. */
	private static void verifyBlockPutInItsCellDuringTheHold() throws Exception {
		try (Room room = new Room(CELL)) {
			ServerSpawnerHoldController hold = room.inShelter();
			room.stand(DOORWAY);
			room.tick(hold);
			room.set(CELL.above(), Blocks.COBBLESTONE);
			room.until(hold, () -> !room.breaks.isEmpty(), 60);
			check(!room.breaks.isEmpty() && room.breaks.get(0).at.equals(CELL.above()), "a block put in its cell is mined: " + room.mined());
		}
	}

	private interface Interrupt {
		void run(Room room, ServerSpawnerHoldController hold) throws Exception;
	}

	/** Mining the way out open holds the attack key. Whatever takes over from it, the key is let go that same tick. */
	private static void verifyWayOutBreakEndsWhenSomethingElseTakesOver() throws Exception {
		Map<String, Interrupt> interrupts = new java.util.LinkedHashMap<>();
		interrupts.put("a meal", (room, hold) -> {
			room.stand(CELL);
			room.player.getInventory().setItem(3, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.BREAD, 4));
			Method eat = ServerSpawnerHoldController.class.getDeclaredMethod("startEat", ServerPlayer.class, int.class);
			eat.setAccessible(true);
			eat.invoke(hold, room.player, 3);
			room.tick(hold);
		});
		interrupts.put("the walk back into the cell", (room, hold) -> {
			room.stand(TURN);
			set(hold, "returning", true);
			room.tick(hold);
		});
		interrupts.put("a rod trip", (room, hold) -> {
			room.stand(CELL);
			set(hold, "collector", new KillDropCollector(List.of(java.util.UUID.randomUUID()), (body, item) -> true, room.fixture.now, 20_000L));
			room.tick(hold);
		});
		interrupts.put("low health", (room, hold) -> {
			room.stand(CELL);
			room.fixture.body.health(5.0F);
			room.tick(hold);
		});
		interrupts.put("the last rod", (room, hold) -> {
			room.player.getInventory().setItem(4, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.BLAZE_ROD, 7));
			room.tick(hold);
		});
		interrupts.put("the spawner gone", (room, hold) -> {
			room.set(SPAWNER, Blocks.AIR);
			room.tick(hold);
		});
		interrupts.put("a reflex", (room, hold) -> hold.resumed(room.player));
		interrupts.put("a cancel", (room, hold) -> hold.cancel(room.player));
		interrupts.put("a death", (room, hold) -> {
			room.fixture.body.health(0.0F);
			room.tick(hold);
		});
		List<String> held = new ArrayList<>();
		for (var interrupt : interrupts.entrySet()) try (Room room = new Room(CELL)) {
			ServerSpawnerHoldController hold = room.inShelter();
			room.set(TURN, Blocks.COBBLESTONE);
			room.stand(DOORWAY);
			room.until(hold, () -> !room.breaks.isEmpty(), 60);
			check(room.mined().equals(List.of(TURN)) && room.attacking(), "the way out is being mined open: " + room.mined());
			interrupt.getValue().run(room, hold);
			if (room.attacking()) held.add(interrupt.getKey());
		}
		check(held.isEmpty(), "the attack key is let go for all of these: " + held);
	}

	/** A break that fails is tried again 2 s later, three times in all, and then the way out is left and the key with it. */
	private static void verifyWayOutIsTriedThreeTimes() throws Exception {
		try (Room room = new Room(CELL)) {
			ServerSpawnerHoldController hold = room.inShelter();
			room.breaksFail = true;
			room.set(TURN, Blocks.COBBLESTONE);
			room.stand(DOORWAY);
			for (int i = 0; i < 200; i++) room.tick(hold);
			check(room.mined().equals(List.of(TURN, TURN, TURN)), "three goes at the way out: " + room.mined());
			check(!room.attacking() && room.facts(hold).contains("blocked way out: BREAK_FAILED, again, BREAK_FAILED, again, BREAK_FAILED"), "and the end message says so: " + room.facts(hold));
		}
	}

	/** The doorway is blocked where the body cannot see or reach it: it walks to the way in, not to another site or through a wall. */
	private static void verifyWalksUpToABlockOutOfSight() throws Exception {
		try (Room room = new Room(CELL)) {
			room.usedShelter();
			room.set(DOORWAY, Blocks.CRAFTING_TABLE);
			room.stand(new BlockPos(9, 64, 0));
			ServerSpawnerHoldController hold = room.order();
			room.tick(hold);
			check(TURN.equals(get(hold, "pocketStep")), "it walks to the way in: " + get(hold, "pocketStep") + ", phase " + get(hold, "phase"));
			room.stand(TURN);
			room.until(hold, () -> !room.breaks.isEmpty(), 60);
			check(room.mined().equals(List.of(DOORWAY)), "and mines the table there: " + room.mined());
			room.set(DOORWAY, Blocks.AIR);
			room.stand(CELL);
			room.until(hold, () -> room.holding(hold), 60);
			check(room.holding(hold) && CELL.equals(get(hold, "cell")), "then it holds in its own cell");
		}
	}

	/** Each reason not to walk back is in the end message, and none of them starts a walk there. */
	private static void verifyRefusalNamesItsReason() throws Exception {
		Map<String, Interrupt> refusals = new java.util.LinkedHashMap<>();
		refusals.put("no floor at " + DOORWAY.below().toShortString(), (room, hold) -> room.set(DOORWAY.below(), Blocks.AIR));
		refusals.put("lava or water at " + CELL.toShortString(), (room, hold) -> room.set(CELL, Blocks.LAVA));
		refusals.put("a block that holds things at " + CELL.toShortString(), (room, hold) -> room.set(CELL, Blocks.FURNACE));
		refusals.put("1 wall blocks missing, carries 0", (room, hold) -> {
			room.set(CELL.relative(Direction.EAST), Blocks.AIR);
			room.player.getInventory().setItem(2, net.minecraft.world.item.ItemStack.EMPTY);
		});
		refusals.put("more than 8 blocks away", (room, hold) -> room.stand(new BlockPos(-8, 64, 0)));
		refusals.put("used up: SPAWNER_QUIET", (room, hold) -> {
			Method stop = ServerSpawnerHoldController.class.getDeclaredMethod("stop", ServerPlayer.class, ServerController.TickResult.class);
			stop.setAccessible(true);
			stop.invoke(hold, room.player, ServerController.TickResult.failed("SPAWNER_QUIET", "fixture", 0.0D));
		});
		List<String> wrong = new ArrayList<>();
		for (var refusal : refusals.entrySet()) try (Room room = new Room(CELL)) {
			ServerSpawnerHoldController first = room.inShelter();
			room.stand(OUTSIDE);
			refusal.getValue().run(room, first);
			first.cancel(room.player);
			ServerSpawnerHoldController hold = room.order();
			room.tick(hold);
			String facts = room.facts(hold);
			if (!facts.contains("own shelter: " + refusal.getKey()) || facts.contains(HOME)) wrong.add(refusal.getKey() + " -> " + facts);
		}
		check(wrong.isEmpty(), "every refusal is named: " + wrong);
	}

	/** A death ends the order through cancel. The shelter it died in is not walked back to; one it had put behind it is not brought back. */
	private static void verifyUsedUpAfterADeath() throws Exception {
		for (boolean ticked : new boolean[] {false, true}) try (Room room = new Room(CELL)) {
			ServerSpawnerHoldController first = room.inShelter();
			room.fixture.body.health(0.0F);
			if (ticked) room.tick(first);
			first.cancel(room.player);
			room.fixture.body.health(20.0F);
			room.stand(OUTSIDE);
			ServerSpawnerHoldController hold = room.order();
			room.tick(hold);
			String facts = room.facts(hold);
			check(!facts.contains(HOME) && facts.contains("used up: AGENT_DEAD"), "not back to where it died" + (ticked ? " (ticked)" : "") + ": " + facts);
		}
		try (Room room = new Room(CELL)) {
			room.usedShelter();
			room.stand(OUTSIDE);
			ServerSpawnerHoldController hold = room.order();
			room.tick(hold);
			check(room.facts(hold).contains(HOME), "a cancelled order leaves it: " + room.facts(hold));
		}
	}

	/** An emergency wall-in elsewhere has no way out round a corner: the finished shelter is still the one to go back to. */
	private static void verifyEmergencyWallInDoesNotReplaceIt() throws Exception {
		try (Room room = new Room(CELL)) {
			room.usedShelter();
			room.stand(new BlockPos(6, 64, 5));
			System.setProperty(OWN_SHELTER, "false");
			ServerSpawnerHoldController hurt = room.order();
			System.setProperty(OWN_SHELTER, "true");
			room.walledInAt(hurt, new BlockPos(6, 64, 5));
			hurt.cancel(room.player);
			room.stand(OUTSIDE);
			ServerSpawnerHoldController hold = room.order();
			room.tick(hold);
			check(room.facts(hold).contains(HOME), "back to the finished shelter: " + room.facts(hold));
		}
	}

	/** Hurt on the way home it walls in where it stands. Healed, it goes on home and does not build a second shelter there. */
	private static void verifyHealsOnTheWayAndGoesOnHome() throws Exception {
		try (Room room = new Room(CELL)) {
			room.usedShelter();
			room.stand(OUTSIDE);
			ServerSpawnerHoldController hold = room.order();
			room.tick(hold);
			check(room.facts(hold).contains(HOME), "on its way home");
			room.walledInAt(hold, OUTSIDE);
			room.until(hold, () -> !room.holding(hold), 10);
			room.tick(hold);
			check(CELL.equals(get(hold, "cell")), "healed, it goes on home: cell " + get(hold, "cell") + ", phase " + get(hold, "phase"));
			room.stand(CELL);
			room.until(hold, () -> room.holding(hold), 60);
			check(room.holding(hold) && CELL.equals(get(hold, "cell")), "and holds there");
		}
	}

	/**
	 * A fireball knocks it off the table in its doorway into its own cell, badly hurt. It walls in there; healed, it opens the
	 * doorway it built (the table) and holds with its turn, instead of digging a second way out through its own wall.
	 */
	private static void verifyHurtInItsOwnCellOpensItsOwnDoorway() throws Exception {
		try (Room room = new Room(CELL)) {
			room.usedShelter();
			room.set(DOORWAY, Blocks.CRAFTING_TABLE);
			room.stand(TURN);
			ServerSpawnerHoldController hold = room.order();
			room.tick(hold);
			check("UNBOX".equals(get(hold, "phase").toString()), "clearing its doorway: " + get(hold, "phase"));
			room.stand(CELL);
			room.fixture.body.health(9.0F);
			room.until(hold, () -> room.holding(hold), 20);
			check(room.holding(hold) && CELL.equals(get(hold, "cell")), "walled in in its cell: " + get(hold, "phase") + " " + get(hold, "cell"));
			check(Direction.WEST.equals(get(hold, "opening")) && Direction.SOUTH.equals(get(hold, "mouth")),
					"it keeps its doorway and turn: " + get(hold, "opening") + ", " + get(hold, "mouth"));
			// The wall-in put the window in above the table.
			room.set(DOORWAY.above(), Blocks.COBBLESTONE);
			room.breaks.clear();
			room.fixture.body.health(20.0F);
			room.until(hold, () -> !room.breaks.isEmpty(), 200);
			check(room.mined().equals(List.of(DOORWAY)), "healed, it mines the slow table first, behind the closed window: " + room.mined());
			room.set(DOORWAY, Blocks.AIR);
			room.until(hold, () -> room.breaks.size() > 1, 20);
			room.set(DOORWAY.above(), Blocks.AIR);
			for (int i = 0; i < 20; i++) room.tick(hold);
			check(room.holding(hold) && room.mined().equals(List.of(DOORWAY, DOORWAY.above())) && Direction.SOUTH.equals(get(hold, "mouth")),
					"then the window, no wall, and it holds there: " + room.mined());
		}
	}

	/**
	 * On top of the table in its own doorway, hurt and under fire: its cell is one step down. It drops in, and mines the table
	 * from the cell, instead of mining under itself or walling in on top. If it cannot get off, it clears the way in as before.
	 */
	private static void verifyDropsInOverTheBlockInItsDoorway() throws Exception {
		try (Room room = new Room(CELL)) {
			room.usedShelter();
			room.set(DOORWAY, Blocks.CRAFTING_TABLE);
			room.stand(DOORWAY.above());
			ServerSpawnerHoldController hold = room.order();
			room.tick(hold);
			room.breaks.clear();
			room.fixture.body.health(9.0F);
			for (int i = 0; i < 10; i++) room.tick(hold);
			AgentInputState input = room.input();
			check(input != null && input.forward() == 1.0F && !input.attack() && Math.abs(input.yaw() + 90.0F) < 1.0F, "it moves at its cell: " + input);
			check(room.breaks.isEmpty() && get(hold, "emergency") == null, "it neither mines nor walls in up there: " + room.mined());
			room.stand(CELL);
			room.fixture.body.health(20.0F);
			room.until(hold, () -> !room.breaks.isEmpty(), 60);
			check(room.holding(hold) && room.mined().equals(List.of(DOORWAY)), "in its cell it mines the table: " + get(hold, "phase") + " " + room.mined());
			check(room.input() == null || room.input().forward() == 0.0F, "it has let go of forward: " + room.input());
		}
		try (Room room = new Room(CELL)) {
			room.usedShelter();
			room.set(DOORWAY, Blocks.CRAFTING_TABLE);
			room.stand(DOORWAY.above());
			ServerSpawnerHoldController hold = room.order();
			for (int i = 0; i < 80; i++) room.tick(hold);
			check("UNBOX".equals(get(hold, "phase").toString()), "stuck on top, it goes on clearing the way in from there: " + get(hold, "phase"));
		}
	}

	/** The order starts with the body in the air (a fireball's knock): it waits to land instead of picking a new site. */
	private static void verifyKnockedUpDoesNotPickAnotherSite() throws Exception {
		try (Room room = new Room(CELL)) {
			room.usedShelter();
			room.stand(OUTSIDE);
			room.fixture.body.airborne(true);
			ServerSpawnerHoldController hold = room.order();
			for (int i = 0; i < 5; i++) room.tick(hold);
			room.fixture.body.airborne(false);
			room.tick(hold);
			check(CELL.equals(get(hold, "cell")) && room.facts(hold).contains(HOME), "home once it lands: cell " + get(hold, "cell"));
		}
	}

	/** Off, an order beside the shelter behaves as before the switch: nothing is mined and nothing says own shelter. */
	private static void verifySwitchOff() throws Exception {
		try (Room room = new Room(CELL)) {
			room.usedShelter();
			room.set(TURN, Blocks.COBBLESTONE);
			room.stand(CELL);
			ServerSpawnerHoldController hold = room.order();
			for (int i = 0; i < 60; i++) room.tick(hold);
			check(room.holding(hold) && room.breaks.isEmpty(), "the blocked way out is left: " + room.mined());
			hold.cancel(room.player);
			check(!room.facts(hold).contains("own shelter") && !room.facts(hold).contains("way out"), "nothing of it in the end message");
			room.set(TURN, Blocks.AIR);
			room.stand(OUTSIDE);
			ServerSpawnerHoldController second = room.order();
			room.tick(second);
			check(!room.facts(second).contains("own shelter"), "no walk back: " + room.facts(second));
		}
	}

	/** A shelter as in the recorded room: the table in its doorway is closer to the spawner than any cell may be. */
	private static final BlockPos NEAR_CELL = new BlockPos(-2, 64, -2);
	private static final Direction NEAR_OPENING = Direction.SOUTH, NEAR_MOUTH = Direction.EAST;

	private static Set<BlockPos> box(BlockPos from, BlockPos to) {
		Set<BlockPos> box = new java.util.HashSet<>();
		for (BlockPos at : BlockPos.betweenClosed(from, to)) box.add(at.immutable());
		return box;
	}

	/**
	 * On the table in its own doorway with everything else forgotten, its shelter looks like a pocket: neither the pocket
	 * rule nor the barrier rule digs through it, and the order still ends, with the reason.
	 */
	private static void verifyDigsNoWayOutThroughItsOwnShelter() throws Exception {
		List<String> wrong = new ArrayList<>();
		for (String rule : List.of("pocket", "barrier", "high barrier")) try (Room room = new Room(NEAR_CELL)) {
			int up = rule.equals("high barrier") ? 3 : 0;
			BlockPos cell = NEAR_CELL.above(up), doorway = cell.relative(NEAR_OPENING);
			for (int x = -4; x <= 4; x++) for (int z = -4; z <= 4; z++) if (up > 0) room.set(new BlockPos(x, 66, z), Blocks.NETHER_BRICKS);
			room.stand(cell);
			room.shelter(cell, NEAR_OPENING, NEAR_MOUTH, up > 0 ? Blocks.NETHER_BRICKS : Blocks.COBBLESTONE).cancel(room.player);
			room.set(doorway, Blocks.CRAFTING_TABLE);
			room.stand(doorway.above());
			room.sees = box(cell.offset(-1, -1, -1), cell.offset(0, 2, 2));
			// A strip of floor past the way out: too much for a pocket, too little for another shelter.
			if (!rule.equals("pocket")) room.sees.addAll(box(doorway.offset(1, -1, 0), doorway.offset(5, 2, 0)));
			SeenTerrain.forget(room.player);
			ServerSpawnerHoldController hold = room.order();
			ServerController.TickResult end = room.play(hold, 900);
			if (!room.mined().isEmpty()) wrong.add(rule + " mined " + room.mined());
			else if (end.state() != ServerController.State.FAILED || !end.message().contains("own shelter: not dug through at")) wrong.add(rule + " ended " + end);
		}
		check(wrong.isEmpty(), "its own shelter stays whole and the order ends: " + wrong);
	}

	/** Shut in between these walls beside its own shelter: north is its own wall, two high. */
	private static ServerSpawnerHoldController shutInBesideItsShelter(Room room, Block east, Block south, Block west) throws Exception {
		BlockPos feet = NEAR_CELL.relative(Direction.WEST, 2);
		room.stand(NEAR_CELL);
		room.shelter(NEAR_CELL, NEAR_OPENING, NEAR_MOUTH, Blocks.COBBLESTONE).cancel(room.player);
		room.stand(feet);
		for (int y = 0; y < 2; y++) {
			if (east != null) room.set(feet.offset(1, y, 0), east);
			room.set(feet.offset(0, y, 1), south);
			room.set(feet.offset(-1, y, 0), west);
			room.set(feet.offset(0, y, -1), Blocks.OBSIDIAN);
		}
		room.set(feet.above(2), Blocks.OBSIDIAN);
		room.sees = box(feet.offset(-1, -1, -1), feet.offset(1, 2, 1));
		SeenTerrain.forget(room.player);
		ServerSpawnerHoldController hold = room.order();
		// This spot has been given up as a cell, or the hold would settle in it.
		@SuppressWarnings("unchecked") List<BlockPos> tried = (List<BlockPos>) get(hold, "triedSites");
		tried.add(feet);
		return hold;
	}

	/** Really shut in, it digs out: past its own wall where it can, through it where that is all there is. */
	private static void verifyStillDigsOutOfARealPocket() throws Exception {
		BlockPos feet = NEAR_CELL.relative(Direction.WEST, 2), own = feet.east(), other = feet.south();
		try (Room room = new Room(NEAR_CELL)) {
			ServerSpawnerHoldController hold = shutInBesideItsShelter(room, null, Blocks.NETHERRACK, Blocks.OBSIDIAN);
			room.play(hold, 200);
			check(room.mined().stream().limit(2).toList().equals(List.of(other.above(), other)), "the way out that is not its shelter: " + room.mined());
		}
		try (Room room = new Room(NEAR_CELL)) {
			ServerSpawnerHoldController hold = shutInBesideItsShelter(room, null, Blocks.OBSIDIAN, Blocks.OBSIDIAN);
			room.play(hold, 200);
			check(room.mined().stream().limit(2).toList().equals(List.of(own.above(), own)), "shut in with nothing else to dig, its own wall: " + room.mined());
		}
		// The same blocks count for nothing once the shelter is used up, or when another spawner's fight built them.
		for (String field : List.of("usedUp", "spawner")) try (Room room = new Room(NEAR_CELL)) {
			room.stand(NEAR_CELL);
			ServerSpawnerHoldController first = room.shelter(NEAR_CELL, NEAR_OPENING, NEAR_MOUTH, Blocks.COBBLESTONE);
			if (field.equals("usedUp")) {
				Method stop = ServerSpawnerHoldController.class.getDeclaredMethod("stop", ServerPlayer.class, ServerController.TickResult.class);
				stop.setAccessible(true);
				stop.invoke(first, room.player, ServerController.TickResult.failed("SPAWNER_QUIET", "fixture", 0.0D));
			}
			first.cancel(room.player);
			BlockPos doorway = NEAR_CELL.relative(NEAR_OPENING);
			room.set(doorway, Blocks.CRAFTING_TABLE);
			room.stand(doorway.above());
			room.sees = box(NEAR_CELL.offset(-1, -1, -1), NEAR_CELL.offset(0, 2, 2));
			SeenTerrain.forget(room.player);
			ServerSpawnerHoldController hold = room.order();
			if (field.equals("spawner")) set(hold, "spawner", SPAWNER.south());
			room.until(hold, () -> !room.breaks.isEmpty(), 200);
			check(!room.breaks.isEmpty(), "not a shelter to keep (" + field + "), so it digs as before");
		}
	}

	/** Healed behind its closed doorway, it still opens that doorway, window first. */
	private static void verifyStillOpensItsOwnDoorway() throws Exception {
		try (Room room = new Room(CELL)) {
			room.usedShelter();
			room.set(DOORWAY, Blocks.COBBLESTONE);
			room.set(DOORWAY.above(), Blocks.COBBLESTONE);
			ServerSpawnerHoldController hold = room.order();
			room.play(hold, 60);
			check(room.holding(hold) && room.mined().equals(List.of(DOORWAY.above(), DOORWAY)), "its own doorway is opened again: " + room.mined());
		}
	}

	/**
	 * Boxed in, the body takes the spot it stands on as its cell and opens a doorway: not through its own shelter, unless it
	 * is shut in with no other way. Its own closed doorway is no wall.
	 */
	private static void verifyAdoptsNoCellThroughItsOwnShelter() throws Exception {
		List<String> wrong = new ArrayList<>();
		// On the table in its own doorway, its cell is one step down. A used-up shelter is not kept.
		for (boolean usedUp : new boolean[] {false, true}) try (Room room = new Room(CELL)) {
			ServerSpawnerHoldController first = room.inShelter();
			if (usedUp) {
				Method stop = ServerSpawnerHoldController.class.getDeclaredMethod("stop", ServerPlayer.class, ServerController.TickResult.class);
				stop.setAccessible(true);
				stop.invoke(first, room.player, ServerController.TickResult.failed("SPAWNER_QUIET", "fixture", 0.0D));
			}
			first.cancel(room.player);
			room.set(DOORWAY, Blocks.CRAFTING_TABLE);
			room.stand(DOORWAY.above());
			room.sees = box(DOORWAY.offset(-1, -1, -1), CELL.offset(1, 2, 0));
			SeenTerrain.forget(room.player);
			ServerSpawnerHoldController hold = room.order();
			ServerController.TickResult end = room.play(hold, 900);
			boolean kept = room.mined().isEmpty() && end.state() == ServerController.State.FAILED && end.message().contains("own shelter: not dug through at");
			boolean adopted = !room.mined().isEmpty() && log(hold).contains("adopting cell and opening west doorway");
			if (usedUp ? !adopted : !kept) wrong.add("on its table, used up " + usedUp + ": mined " + room.mined() + ", " + end + " " + log(hold));
		}
		// Shut in beside its shelter: the way out that is not its own, or its own wall where that is all there is.
		BlockPos feet = NEAR_CELL.relative(Direction.WEST, 2);
		for (Direction way : List.of(Direction.SOUTH, Direction.EAST)) try (Room room = new Room(NEAR_CELL)) {
			ServerSpawnerHoldController hold = shutInBesideItsShelter(room, null, way == Direction.SOUTH ? Blocks.NETHERRACK : Blocks.OBSIDIAN, Blocks.OBSIDIAN);
			((List<?>) get(hold, "triedSites")).remove(feet);
			room.play(hold, 200);
			BlockPos out = feet.relative(way);
			if (!log(hold).contains("adopting cell and opening " + way.getSerializedName() + " doorway") || !room.mined().stream().limit(2).toList().equals(List.of(out.above(), out)))
				wrong.add("shut in, way out " + way + ": mined " + room.mined() + " " + log(hold));
		}
		// Healed in its cell behind its closed doorway, with the last hold and the rest forgotten.
		try (Room room = new Room(CELL)) {
			room.usedShelter();
			((Map<?, ?>) field(ServerSpawnerHoldController.class, "LAST_HOLD").get(null)).remove(room.player.getUUID());
			room.set(DOORWAY, Blocks.COBBLESTONE);
			room.set(DOORWAY.above(), Blocks.COBBLESTONE);
			room.sees = box(CELL.offset(-1, -1, -1), CELL.offset(1, 2, 1));
			SeenTerrain.forget(room.player);
			ServerSpawnerHoldController hold = room.order();
			room.play(hold, 200);
			if (!log(hold).contains("adopting cell and opening west doorway") || !room.mined().equals(List.of(DOORWAY.above(), DOORWAY)))
				wrong.add("its own doorway: mined " + room.mined() + " " + log(hold));
		}
		check(wrong.isEmpty(), "a doorway is opened in cover, not in its own shelter: " + wrong);
	}

	private static String log(ServerSpawnerHoldController hold) throws Exception {
		return String.valueOf(get(hold, "log"));
	}

	private static final class Room implements AutoCloseable {
		final EndermanHuntTickVerification.Fixture fixture = EndermanHuntTickVerification.Fixture.create();
		final ServerPlayer player = fixture.player;
		final List<Break> breaks = new ArrayList<>();
		boolean breaksFail;
		/** All that the body can see from here on, or null for everything near. */
		Set<BlockPos> sees;
		/** The next {@code failsLeft} breaks end with {@code failCode}: as the reason of a break under way, or refused at its start. */
		String failCode = "BREAK_FAILED";
		boolean failRefuses;
		int failsLeft;
		boolean protectedBlocks;

		Room(BlockPos stand) throws Exception {
			for (int x = -12; x <= 14; x++) for (int z = -12; z <= 12; z++) set(new BlockPos(x, 63, z), Blocks.NETHER_BRICKS);
			set(SPAWNER, Blocks.SPAWNER);
			player.getInventory().setItem(2, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.COBBLESTONE, 64));
			stand(stand);
		}

		void set(BlockPos at, Block block) {
			fixture.level.blocks.put(at.immutable(), block.defaultBlockState());
		}

		void stand(BlockPos at) {
			fixture.move(Vec3.atBottomCenterOf(at));
		}

		ServerSpawnerHoldController order() {
			JsonObject args = new JsonObject();
			args.addProperty("mob", "minecraft:blaze");
			args.addProperty("untilItem", "minecraft:blaze_rod");
			args.addProperty("untilCount", 7);
			args.addProperty("fleeAtHealth", 6);
			args.addProperty("timeoutMs", 180_000L);
			return new ServerSpawnerHoldController(player, args, protection(), SPAWNER, roofing(), fixture.now);
		}

		/** An order that is mining its way out of a pocket through these blocks. */
		@SuppressWarnings("unchecked")
		ServerSpawnerHoldController unboxing(BlockPos... blocks) throws Exception {
			ServerSpawnerHoldController hold = order();
			for (BlockPos at : blocks) set(at, Blocks.COBBLESTONE);
			SpawnerHoldTickVerification.set(hold, "phase", Enum.valueOf(phaseType(), "UNBOX"));
			((java.util.ArrayDeque<BlockPos>) get(hold, "pocketClear")).addAll(List.of(blocks));
			return hold;
		}

		/** Its finished shelter, and an order holding in it. */
		ServerSpawnerHoldController inShelter() throws Exception {
			return shelter(CELL, Direction.WEST, Direction.SOUTH, Blocks.COBBLESTONE);
		}

		ServerSpawnerHoldController shelter(BlockPos cell, Direction opening, Direction mouth, Block wallBlock) throws Exception {
			for (BlockPos at : ServerSpawnerHoldController.shelterCells(cell, opening)) set(at, wallBlock);
			for (ServerShelterController.Cell wall : ServerShelterController.turnWalls(cell.relative(opening), opening, mouth)) set(wall.at(), wallBlock);
			ServerSpawnerHoldController hold = order();
			SpawnerHoldTickVerification.set(hold, "cell", cell);
			SpawnerHoldTickVerification.set(hold, "opening", opening);
			SpawnerHoldTickVerification.set(hold, "mouth", mouth);
			SpawnerHoldTickVerification.set(hold, "blockItem", "minecraft:cobblestone");
			Method enter = ServerSpawnerHoldController.class.getDeclaredMethod("enterHold", ServerPlayer.class);
			enter.setAccessible(true);
			enter.invoke(hold, player);
			tick(hold);
			return hold;
		}

		/** Its finished shelter, the order that held there cancelled. */
		void usedShelter() throws Exception {
			inShelter().cancel(player);
		}

		private ServerProtectionPolicy protection() {
			return new ServerProtectionPolicy() {
				@Override public boolean mayModifyBlock(ServerPlayer agent, net.minecraft.server.level.ServerLevel level, BlockPos position) { return !protectedBlocks; }
				@Override public boolean mayInteractWithEntity(ServerPlayer agent, net.minecraft.world.entity.Entity entity) { return true; }
				@Override public boolean mayInteractWithBlock(ServerPlayer agent, net.minecraft.server.level.ServerLevel level, BlockPos position) { return true; }
			};
		}

		/** In the doorway of its finished shelter with a block in the cell's head space, and an order to hold again. */
		ServerSpawnerHoldController blockedInside() throws Exception {
			usedShelter();
			set(CELL.above(), Blocks.COBBLESTONE);
			stand(DOORWAY);
			return order();
		}

		/** The wall-in for low health has just finished round this spot (its walls are not built here). */
		void walledInAt(ServerSpawnerHoldController hold, BlockPos at) throws Exception {
			SpawnerHoldTickVerification.set(hold, "emergency", done());
			SpawnerHoldTickVerification.set(hold, "emergencyCell", at);
			SpawnerHoldTickVerification.set(hold, "emergencyOpening", Direction.NORTH);
			tick(hold);
			check(at.equals(get(hold, "cell")), "walled in at " + at.toShortString() + ": " + get(hold, "cell"));
		}

		boolean holding(ServerSpawnerHoldController hold) {
			try { return "HOLD".equals(get(hold, "phase").toString()); }
			catch (Exception unreadable) { throw new IllegalStateException(unreadable); }
		}

		List<BlockPos> mined() {
			return breaks.stream().map(b -> b.at).toList();
		}

		String facts(ServerSpawnerHoldController hold) {
			return hold.stoppedBodyFacts(player);
		}

		ServerController.TickResult tick(ServerSpawnerHoldController hold) throws Exception {
			fixture.level.time++;
			fixture.now += 50L;
			lookRound();
			return hold.tick(player, fixture.now);
		}

		void until(ServerSpawnerHoldController hold, java.util.function.BooleanSupplier done, int ticks) throws Exception {
			for (int i = 0; i < ticks && !done.getAsBoolean(); i++) tick(hold);
		}

		/** Ticks until the order ends; every block it starts on is gone the tick after. */
		ServerController.TickResult play(ServerSpawnerHoldController hold, int ticks) throws Exception {
			ServerController.TickResult result = ServerController.TickResult.running(0.0D);
			for (int i = 0, gone = 0; i < ticks && result.state() == ServerController.State.RUNNING; i++) {
				result = tick(hold);
				while (gone < breaks.size()) set(breaks.get(gone++).at, Blocks.AIR);
			}
			return result;
		}

		AgentInputState input() {
			return AgentInputRuntime.controller(player).currentState(AgentInputRuntime.requireAgentId(player)).orElse(null);
		}

		boolean attacking() {
			return AgentInputRuntime.controller(player).currentState(AgentInputRuntime.requireAgentId(player)).map(AgentInputState::attack).orElse(false);
		}

		/** The body has just looked at everything near: its seen terrain is the room as it is. */
		void lookRound() throws Exception {
			SeenTerrain.of(player);
			Object state = EndermanHuntTickVerification.seenTerrainPlayers().get(player);
			Object memory = field(state.getClass(), "memory").get(state);
			Method learn = memory.getClass().getDeclaredMethod("learn", long.class, Object.class, long.class, long.class);
			learn.setAccessible(true);
			for (BlockPos at : sees != null ? sees : BlockPos.betweenClosed(-12, 62, -12, 14, 70, 12))
				learn.invoke(memory, at.asLong(), fixture.level.getBlockState(at), fixture.level.time, SeenTerrain.MEMORY_TICKS);
		}

		private ServerFightUntilController.Roofing roofing() {
			return new ServerFightUntilController.Roofing() {
				@Override public String blockItem(ServerPlayer body) { return "minecraft:cobblestone"; }
				@Override public ServerController shelter(BlockPos center, Direction opening, String itemId, boolean sneak, long timeoutMs, long now) { return done(); }
				@Override public ServerController shelterTurn(BlockPos doorway, Direction opening, Direction mouth, String itemId, long timeoutMs, long now) { return done(); }
				@Override public ServerController seal(BlockPos center, Direction opening, String itemId, long timeoutMs, long now) { return done(); }
				@Override public Vec3 aim(ServerPlayer body, BlockPos at, Direction face, String itemId) { return Vec3.atCenterOf(at); }
				@Override public String place(ServerPlayer body, BlockPos at, Direction face, String itemId) { return null; }
				@Override public ServerController clear(ServerPlayer body, BlockPos at, long timeoutMs) {
					boolean fails = failsLeft > 0;
					Break mined = new Break(at.immutable(), breaksFail || fails, fails ? failCode : "BREAK_FAILED", () -> failsLeft--);
					breaks.add(mined);
					if (fails && failRefuses) {
						failsLeft--;
						throw new dev.agaminggod.mineagen.agent.AgentDomainException(failCode, "scripted");
					}
					return mined;
				}
			};
		}

		private static ServerController done() {
			return new ServerController() {
				@Override public TickResult tick(ServerPlayer body, long now) { return TickResult.succeeded("BUILT", "scripted"); }
				@Override public void cancel(ServerPlayer body) { }
			};
		}

		@Override public void close() throws Exception { fixture.close(); }
	}

	private static final class Break implements ServerController {
		final BlockPos at;
		final boolean fails;
		private final String code;
		private final Runnable failed;
		private InputLease lease;
		private int ticks;

		Break(BlockPos at, boolean fails, String code, Runnable failed) {
			this.at = at;
			this.fails = fails;
			this.code = code;
			this.failed = failed;
		}

		@Override public TickResult tick(ServerPlayer body, long now) {
			var input = AgentInputRuntime.controller(body);
			lease = input.acquireOrReuse(AgentInputRuntime.requireAgentId(body), InputOwner.INTERACTION, 300, lease);
			boolean there = !body.level().getBlockState(at).isAir();
			input.apply(lease, new AgentInputState(0.0F, 0.0F, false, false, false, there, false, body.getYRot(), body.getXRot(),
					body.getInventory().getSelectedSlot(), InteractionHand.MAIN_HAND));
			if (fails && ++ticks > 10) {
				failed.run();
				return TickResult.failed(code, "scripted", 0.0D);
			}
			return there ? TickResult.running(0.0D) : TickResult.succeeded("BLOCK_BROKEN", "scripted");
		}

		@Override public void cancel(ServerPlayer body) {
			if (lease != null) AgentInputRuntime.controller(body).release(lease);
			lease = null;
		}
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	private static Class<Enum> phaseType() throws Exception {
		return (Class<Enum>) field(ServerSpawnerHoldController.class, "phase").getType();
	}

	private static Field field(Class<?> owner, String name) throws Exception {
		Field field = owner.getDeclaredField(name);
		field.setAccessible(true);
		return field;
	}

	private static Object get(ServerSpawnerHoldController hold, String name) throws Exception {
		return field(ServerSpawnerHoldController.class, name).get(hold);
	}

	private static void set(ServerSpawnerHoldController hold, String name, Object value) throws Exception {
		field(ServerSpawnerHoldController.class, name).set(hold, value);
	}

	private static void check(boolean condition, String label) {
		if (!condition) throw new AssertionError(label);
		assertions++;
	}
}
