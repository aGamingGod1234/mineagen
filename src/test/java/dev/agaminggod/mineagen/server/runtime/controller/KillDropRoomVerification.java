package dev.agaminggod.mineagen.server.runtime.controller;

/** Which junk stack a collector throws away so a kill drop fits, and the kill's drop-age window. */
public final class KillDropRoomVerification {
	private KillDropRoomVerification() {
	}

	public static int verify() {
		int checks = 0;
		String bone = "minecraft:bone";
		checks += check(-1, slot(new String[] { "minecraft:diamond", "minecraft:iron_ingot" }, new int[] { 3, 9 }, bone), "no junk: nothing is thrown");
		checks += check(2, slot(new String[] { "minecraft:diamond", "minecraft:dirt", "minecraft:gravel" }, new int[] { 3, 40, 12 }, bone), "the smallest junk stack goes");
		checks += check(1, slot(new String[] { "minecraft:cobblestone", "minecraft:cobblestone" }, new int[] { 64, 10 }, bone), "cobble goes while 16 building blocks stay");
		checks += check(-1, slot(new String[] { "minecraft:cobblestone", "minecraft:cobbled_deepslate" }, new int[] { 12, 10 }, bone), "a stack that would leave under 16 cobble is kept");
		checks += check(-1, slot(new String[] { "minecraft:dirt", "minecraft:andesite" }, new int[] { 14, 10 }, bone), "the 16-block floor counts every junk kind (dirt and andesite are pillar blocks too)");
		checks += check(1, slot(new String[] { "minecraft:dirt", "minecraft:andesite" }, new int[] { 20, 10 }, bone), "a stack goes when 16 others stay");
		checks += check(-1, slot(new String[] { "minecraft:dirt" }, new int[] { 64 }, "minecraft:gravel"), "junk is never thrown to take junk");
		checks += check(-1, slot(new String[] { "minecraft:dirt" }, new int[] { 64 }, "minecraft:dirt"), "never the item being collected");
		checks += check(0, KillDropCollector.junkSlot(new String[] { "minecraft:granite", "minecraft:cobblestone" }, new int[] { 20, 64 }, "minecraft:cobblestone",
				KillDropCollector.junkBut("minecraft:cobblestone"), KillDropCollector.JUNK, true), "junk asked for by name (a cobblestone vein) costs another junk kind, never its own");
		checks += check(-1, KillDropCollector.junkSlot(new String[] { "minecraft:granite", "minecraft:cobblestone" }, new int[] { 20, 10 }, "minecraft:cobblestone",
				KillDropCollector.junkBut("minecraft:cobblestone"), KillDropCollector.JUNK, true), "asked-for junk still leaves 16 building blocks");
		checks += check(KillDropCollector.JUNK.size(), KillDropCollector.junkBut(bone).size(), "every junk kind may go for a drop that is not junk");
		// With body.junkRoom on, the stone for the next furnace or stone pickaxe stays too, and gravel until there is flint.
		String[] stones = { "minecraft:cobblestone", "minecraft:gravel", "minecraft:granite" };
		int[] some = { 10, 12, 40 };
		checks += check(2, needs(stones, some), "the last cobblestone and the only gravel stay; the bigger granite stack goes");
		checks += check(0, KillDropCollector.junkSlot(stones, some, bone, KillDropCollector.JUNK, KillDropCollector.JUNK, false), "switch off: the smallest stack goes as before");
		checks += check(1, needs(new String[] { "minecraft:cobblestone", "minecraft:gravel", "minecraft:granite", "minecraft:flint" }, new int[] { 10, 12, 40, 1 }), "with flint in the bag gravel is junk again");
		checks += check(-1, needs(new String[] { "minecraft:cobblestone", "minecraft:cobbled_deepslate" }, new int[] { 10, 16 }), "the last stack of stone stays");
		checks += check(0, needs(new String[] { "minecraft:cobblestone", "minecraft:cobbled_deepslate" }, new int[] { 10, 64 }), "either stone counts: 64 of the two together stay");
		checks += check(-1, needs(new String[] { "minecraft:cobblestone", "minecraft:gravel" }, new int[] { 20, 20 }), "nothing goes when only the last stone and the only gravel are left");
		String[] ids = new String[41];
		int[] counts = new int[41];
		ids[0] = "minecraft:dirt";
		counts[0] = 20;
		ids[38] = "minecraft:dirt";
		counts[38] = 4;
		checks += check(-1, KillDropCollector.junkSlot(ids, counts, bone), "armour and offhand slots are neither thrown nor counted toward the floor");
		checks += check(2, KillDropCollector.ROOM_STACKS, "two stacks a run at most");
		checks += verifyDigRoom();
		checks += verifyKept();
		// After a reflex pause the kill's own loot is not filtered as old.
		checks += check(ServerFightController.DROP_AGE_TICKS, ServerFightController.dropAgeLimit(100L, 100L), "a death seen at once keeps 5 ticks");
		checks += check(ServerFightController.DROP_AGE_TICKS + 30, ServerFightController.dropAgeLimit(130L, 100L), "a 30-tick pause widens the window by 30");
		checks += check(60, ServerFightController.dropAgeLimit(10_000L, 100L), "capped at 3 s");
		checks += check(ServerFightController.DROP_AGE_TICKS, ServerFightController.dropAgeLimit(100L, Long.MIN_VALUE / 2L), "unknown keeps 5 ticks");
		return checks;
	}

	/** dig_to's make-room with a full inventory must not throw a whole 64 of cobblestone to take one cobblestone. */
	private static int verifyDigRoom() {
		int checks = 0;
		java.util.Set<String> discard = java.util.Set.of("minecraft:cobblestone", "minecraft:cobbled_deepslate", "minecraft:diorite",
				"minecraft:andesite", "minecraft:granite", "minecraft:tuff", "minecraft:dirt", "minecraft:gravel");
		String[] ids = { "minecraft:cobblestone", "minecraft:iron_pickaxe", "minecraft:andesite", "minecraft:dirt" };
		int[] counts = { 64, 1, 12, 30 };
		checks += check(ServerDigController.LEAVE_DROP, ServerDigController.roomFor("minecraft:cobblestone", discard, ids, counts, 0),
				"a discard-listed drop stays on the ground: no stack is thrown to take one cobblestone");
		checks += check(ServerDigController.LEAVE_DROP, ServerDigController.roomFor("minecraft:andesite", discard, ids, counts, 0),
				"never one junk kind thrown for another");
		checks += check(2, ServerDigController.roomFor("minecraft:raw_iron", discard, ids, counts, 0),
				"an ore's drop costs the smallest discard-listed stack, not the first full one");
		checks += check(ServerDigController.STOP_FULL, ServerDigController.roomFor("minecraft:raw_iron", discard, ids, counts, 2),
				"two stacks a call at most");
		checks += check(ServerDigController.STOP_FULL, ServerDigController.roomFor("minecraft:raw_iron", java.util.Set.of(), ids, counts, 0),
				"with no discard list nothing is thrown");
		checks += check(ServerDigController.STOP_FULL, ServerDigController.roomFor("minecraft:raw_iron", discard,
				new String[] { "minecraft:cobblestone", "minecraft:iron_pickaxe" }, new int[] { 20, 1 }, 0),
				"a throw that would leave under 16 building blocks stops INVENTORY_FULL instead");
		checks += check(1, ServerDigController.roomFor("minecraft:raw_iron", java.util.Set.of("minecraft:dirt"),
				new String[] { "minecraft:cobblestone", "minecraft:dirt", "minecraft:dirt" }, new int[] { 64, 20, 64 }, 0),
				"only the kinds the call listed are thrown, and the 16 kept count only those");
		return checks;
	}

	/** body.junkRoom: what the order collects is never thrown, nor left on the ground while a stack may go for it. */
	private static int verifyKept() {
		int checks = 0;
		java.util.Set<String> none = java.util.Set.of(), andesite = java.util.Set.of("minecraft:andesite");
		String cobble = "minecraft:cobblestone", iron = "minecraft:raw_iron", dirt = "minecraft:dirt";
		String[] ids = { cobble, "minecraft:andesite", dirt };
		int[] counts = { 64, 10, 40 };
		checks += check(1, own(iron, none, ids, counts), "with no order the smallest stack goes");
		checks += check(2, own(iron, andesite, ids, counts), "an order collecting andesite never throws its andesite");
		checks += check(ServerDigController.STOP_FULL, own(iron, java.util.Set.of("minecraft:andesite", dirt), ids, counts), "when only kept stone is left the dig stops full");
		checks += check(2, own("minecraft:andesite", andesite, ids, counts), "andesite the order collects is taken: dirt goes for it");
		checks += check(ServerDigController.LEAVE_DROP, own("minecraft:andesite", none, ids, counts), "andesite nobody asked for stays on the ground");
		checks += check(ServerDigController.LEAVE_DROP, own(cobble, none, ids, counts), "more cobblestone stays on the ground once the body holds 16");
		checks += check(ServerDigController.LEAVE_DROP, own(cobble, none, new String[] { "minecraft:diamond", dirt }, new int[] { 1, 64 }),
				"no cobblestone held but only the last building blocks to throw: it stays on the ground and the dig goes on");
		checks += check(ServerDigController.STOP_FULL, own(cobble, java.util.Set.of(cobble), new String[] { "minecraft:diamond", dirt }, new int[] { 1, 64 }),
				"cobblestone the order collects stops the dig full instead");
		checks += check(ServerDigController.LEAVE_DROP, own("minecraft:gravel", none, new String[] { "minecraft:diamond", cobble }, new int[] { 1, 64 }),
				"gravel met with only the last stone to throw stays on the ground");
		checks += check(ServerDigController.LEAVE_DROP, ServerDigController.ownRoomFor("minecraft:gravel", none, ids, counts, 2),
				"gravel met after two stacks went stays on the ground");
		checks += check(1, own(cobble, none, new String[] { "minecraft:granite", dirt }, new int[] { 64, 40 }), "no cobblestone held: a dirt stack goes for the first one");
		checks += check(ServerDigController.LEAVE_DROP, own("minecraft:netherrack", none, ids, counts), "no stack is thrown for netherrack");
		checks += check(ServerDigController.STOP_FULL, ServerDigController.ownRoomFor(iron, none, ids, counts, 2), "two stacks a call at most");
		checks += promises(iron, dirt);
		var order = new com.google.gson.JsonObject();
		checks += check(0, KillDropCollector.kept(order).size(), "an order without keep keeps nothing extra");
		var list = new com.google.gson.JsonArray();
		list.add("andesite");
		list.add(cobble);
		order.add("keep", list);
		checks += check(1, KillDropCollector.kept(order).equals(java.util.Set.of("minecraft:andesite", cobble)) ? 1 : 0, "keep takes ids with or without minecraft:");
		return checks;
	}

	/** One spare stack serves one drop: coal's promise takes it out of the bag, so the iron after it stops the dig. */
	private static int promises(String iron, String dirt) {
		int checks = 0;
		java.util.Set<String> none = java.util.Set.of();
		String coal = "minecraft:coal", diamond = "minecraft:diamond";
		ServerDigController.SlotPick pick = (drop, ids, counts, thrown) -> ServerDigController.ownRoomFor(drop, none, ids, counts, thrown);
		var owed = new java.util.LinkedHashSet<>(java.util.List.of(coal));
		String[] one = { diamond, dirt, "minecraft:granite" };
		int[] oneCounts = { 1, 16, 5 };
		ServerDigController.setAsidePromised(owed, one, oneCounts, 0, pick);
		checks += check(1, owed.size(), "a promise the bag can keep stands");
		checks += check(0, oneCounts[2], "the promised stack is out of the count");
		checks += check(ServerDigController.STOP_FULL, ServerDigController.ownRoomFor(iron, none, one, oneCounts, 1), "one spare stack is not promised to a second kind");
		String[] two = { diamond, dirt, "minecraft:granite", "minecraft:tuff" };
		int[] twoCounts = { 1, 16, 5, 9 };
		ServerDigController.setAsidePromised(owed, two, twoCounts, 0, pick);
		checks += check(3, ServerDigController.ownRoomFor(iron, none, two, twoCounts, 1), "with two spare stacks the second kind gets the next one");
		owed.add(iron);
		String[] stale = { diamond, dirt, "minecraft:granite" };
		int[] staleCounts = { 1, 16, 5 };
		ServerDigController.setAsidePromised(owed, stale, staleCounts, 0, pick);
		checks += check(1, owed.contains(iron) ? 0 : 1, "a promise with no stack left is dropped");
		checks += check(1, ServerDigController.calmEnd(ServerController.TickResult.failed("INVENTORY_FULL", "", 0.0D)) ? 1 : 0, "a full bag waits for the drop it promised a slot");
		checks += check(1, ServerDigController.calmEnd(ServerController.TickResult.failed("LAVA_AHEAD", "", 0.0D)) ? 0 : 1, "lava ends the dig at once");
		checks += check(1, ServerDigController.calmEnd(ServerController.TickResult.failed("HOSTILE_NEAR", "", 0.0D)) ? 0 : 1, "a mob ends the dig at once");
		// A zombie 6 blocks off and closing: a climb goes on, a body that stands waiting for its drop does not.
		checks += check(1, ServerDigController.climbsPast(ServerDigController.Pattern.STAIRS_UP, false) && !ServerDigController.stopsClimb(6.0D, 6.5D, 8.0D, true, true, false) ? 1 : 0,
				"a climb goes on past a chaser");
		checks += check(1, !ServerDigController.climbsPast(ServerDigController.Pattern.STAIRS_UP, true) && ServerDigController.stopsDig(6.0D, 6.5D, 8.0D, true, true, false) ? 1 : 0,
				"the same chaser ends the wait at the top of the climb");
		// A drop that rolled to the far side of the next block: one step to the edge of the body's own block brings it within reach.
		checks += check(1, Math.abs(ServerDigController.leanTarget(-264.875D, -264) - -263.7D) < 1.0E-9D ? 1 : 0, "it steps to the near edge of its own block, no further");
		checks += check(1, ServerDigController.leanTarget(-263.6D, -264) == -263.6D ? 1 : 0, "a drop beside the body needs no more than that");
		checks += check(1, ServerDigController.leanTarget(-264.875D, -264) - -264.875D < 1.3D ? 1 : 0, "from there the drop is in reach");
		var reached = ServerController.TickResult.succeeded("DIG_GOAL_REACHED", "Reached y16");
		var hit = ServerDigController.cutShort(ServerController.TickResult.failed("DAMAGE_TAKEN", "Took 3 damage", 0.5D), reached, java.util.List.of("granite*5 for coal"));
		checks += check(1, "DAMAGE_TAKEN".equals(hit.reasonCode()) && hit.state() == ServerController.State.FAILED ? 1 : 0, "a hit during the wait is reported, not the dig's own end");
		checks += check(1, hit.message().contains("DIG_GOAL_REACHED") && hit.message().contains("granite*5 for coal") ? 1 : 0, "with how the dig had ended and what it threw");
		return checks;
	}

	private static int own(String drop, java.util.Set<String> keep, String[] ids, int[] counts) {
		return ServerDigController.ownRoomFor(drop, keep, ids, counts, 0);
	}

	private static int needs(String[] ids, int[] counts) {
		return KillDropCollector.junkSlot(ids, counts, "minecraft:bone", KillDropCollector.JUNK, KillDropCollector.JUNK, true);
	}

	private static int slot(String[] ids, int[] counts, String collecting) {
		return KillDropCollector.junkSlot(ids, counts, collecting);
	}

	private static int check(int expected, int actual, String message) {
		if (expected != actual) throw new AssertionError(message + ": expected " + expected + ", got " + actual);
		return 1;
	}
}
