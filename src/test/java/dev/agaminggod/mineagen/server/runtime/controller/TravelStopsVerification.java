package dev.agaminggod.mineagen.server.runtime.controller;

import java.util.List;

public final class TravelStopsVerification {
	private static int assertions;

	private TravelStopsVerification() {
	}

	public static void main(String[] arguments) {
		System.out.println("PASS: " + verify() + " travel stop assertions");
	}

	public static int verify() {
		assertions = 0;
		verifyHostiles();
		verifyDamage();
		verifyNightTrip();
		verifyBeatable();
		verifyPasses();
		return assertions;
	}

	private static void verifyHostiles() {
		check(TravelStops.stopsFor(false, 5.9D, null, false, "minecraft:zombie"), "anything within 6 stops the trip, targeting or not");
		check(TravelStops.stopsFor(true, 4.0D, 6.5D, false, "minecraft:spider"), "a known one still stops it up close");
		check(!TravelStops.stopsFor(false, 12.0D, null, false, "minecraft:zombie"), "a zombie in view that is not after the body is passed");
		check(!TravelStops.stopsFor(false, 12.0D, null, true, "minecraft:zombie"), "the first sample of a targeting zombie waits for the next to judge closing");
		check(TravelStops.stopsFor(false, 11.5D, 12.0D, true, "minecraft:zombie"), "a targeting zombie closing in stops the trip");
		check(!TravelStops.stopsFor(false, 12.4D, 12.0D, true, "minecraft:zombie"), "a targeting zombie falling behind the sprint is passed");
		check(!TravelStops.stopsFor(false, 11.9D, 12.0D, true, "minecraft:zombie"), "drifting a tenth of a block nearer is not closing in");
		check(TravelStops.stopsFor(false, 14.0D, null, true, "minecraft:skeleton"), "a targeting skeleton stops it at once: it shoots from where it stands");
		check(!TravelStops.stopsFor(false, 14.0D, null, false, "minecraft:skeleton"), "a skeleton not targeting the body is passed");
		check(TravelStops.stopsFor(false, 9.0D, 10.0D, true, "minecraft:creeper"), "a creeper coming at the body stops the trip");
		check(!TravelStops.stopsFor(true, 9.0D, 10.0D, true, "minecraft:creeper"), "one known at the start stops it only up close, as before");
	}

	private static void verifyDamage() {
		check(TravelStops.shrugsOff("sweetBerryBush", false, 0.5F, 0.0F, 19.5F, 8.0F), "a berry-bush scratch is shrugged off");
		check(TravelStops.shrugsOff("cactus", false, 1.0F, 0.5F, 18.5F, 8.0F), "a cactus prick is shrugged off");
		check(TravelStops.shrugsOff("fall", false, 2.0F, 0.0F, 18.0F, 8.0F), "a short drop (2 damage) is shrugged off");
		check(!TravelStops.shrugsOff("fall", false, 3.0F, 0.0F, 17.0F, 8.0F), "a 3-damage fall hands back");
		check(!TravelStops.shrugsOff("sweetBerryBush", false, 1.0F, 3.5F, 15.0F, 8.0F), "past 4 shrugged off on the trip, it hands back");
		check(!TravelStops.shrugsOff("cactus", false, 1.0F, 0.0F, 8.0F, 8.0F), "never once health is at minHealth");
		check(!TravelStops.shrugsOff("mob", true, 0.5F, 0.0F, 19.5F, 8.0F), "any hit from a mob hands back");
		check(!TravelStops.shrugsOff("arrow", true, 1.0F, 0.0F, 19.0F, 8.0F), "an arrow hands back");
		for (String msgId : List.of("onFire", "inFire", "lava", "drown", "inWall", "hotFloor", "freeze", "magic"))
			check(!TravelStops.shrugsOff(msgId, false, 0.5F, 0.0F, 19.5F, 8.0F), msgId + " hands back however small");
		check(!TravelStops.shrugsOff(null, false, 0.5F, 0.0F, 19.5F, 8.0F), "an unknown source hands back");
	}

	private record Track(String type, boolean targeting, double... distances) {
	}

	/**
	 * A night trip's encounters: zombies that never notice the body or fall behind the sprint, a distant spider, a targeting
	 * skeleton, an oncoming creeper, then a berry bush, a cactus and a 2-damage drop: only the skeleton and creeper stop it.
	 */
	private static void verifyNightTrip() {
		List<Track> mobs = List.of(
				new Track("minecraft:zombie", false, 15.0D, 14.0D, 13.5D, 14.5D, 16.0D),
				new Track("minecraft:zombie", false, 12.0D, 11.0D, 10.5D, 11.0D),
				new Track("minecraft:zombie", true, 10.0D, 10.6D, 11.3D, 12.0D, 13.0D),
				new Track("minecraft:husk", true, 15.5D, 15.6D, 16.0D),
				new Track("minecraft:spider", false, 9.0D, 8.0D, 7.5D, 8.5D),
				new Track("minecraft:skeleton", true, 14.0D, 14.0D),
				new Track("minecraft:creeper", true, 11.0D, 10.2D, 9.4D));
		int before = 0, after = 0;
		for (Track mob : mobs) {
			boolean stoppedBefore = false, stoppedAfter = false;
			Double previous = null;
			for (double distance : mob.distances()) {
				stoppedBefore = true;
				if (!stoppedAfter && TravelStops.stopsFor(false, distance, previous, mob.targeting(), mob.type())) stoppedAfter = true;
				previous = distance;
			}
			before += stoppedBefore ? 1 : 0;
			after += stoppedAfter ? 1 : 0;
		}
		float shrugged = 0.0F;
		float health = 20.0F;
		for (Object[] hit : new Object[][] { { "sweetBerryBush", 0.5F }, { "cactus", 1.0F }, { "fall", 2.0F } }) {
			float lost = (Float) hit[1];
			health -= lost;
			before++;
			if (TravelStops.shrugsOff((String) hit[0], false, lost, shrugged, health, 8.0F)) shrugged += lost;
			else after++;
		}
		check(before == 10, "the old rule handed this night trip back 10 times: " + before);
		check(after == 2, "the new rule hands it back twice (the skeleton and the creeper): " + after);
	}

	/** body.passMob: what stops the order even for a mob with no way here, and which mobs need a way at all. */
	private static void verifyPasses() {
		check(TravelStops.mayPass("minecraft:zombie", 4.1D, false, false, 20.0F, false), "a zombie behind a wall over 4 blocks off may be passed");
		check(!TravelStops.mayPass("minecraft:zombie", 4.0D, false, false, 20.0F, false), "one within 4 stops it, way or not");
		check(TravelStops.mayPass("minecraft:creeper", 5.1D, false, false, 20.0F, false), "a creeper over 5 blocks off cannot light");
		check(!TravelStops.mayPass("minecraft:creeper", 5.0D, false, false, 20.0F, false), "a creeper within 5 stops it");
		check(!TravelStops.mayPass("minecraft:creeper", 7.0D, false, false, 20.0F, true) && TravelStops.mayPass("minecraft:creeper", 7.1D, false, false, 20.0F, true),
				"a walk may carry the body to the creeper: 7 blocks");
		check(!TravelStops.mayPass("minecraft:piglin", 11.0D, true, false, 20.0F, false), "a crossbow stops it");
		check(!TravelStops.mayPass("minecraft:zombie", 11.0D, false, true, 20.0F, false), "one that has just hit the body stops it");
		check(!TravelStops.mayPass("minecraft:zombie", 11.0D, false, false, 9.5F, false), "low health stops it");
		check(TravelStops.farOff("minecraft:creeper", 12.1D, true) && !TravelStops.farOff("minecraft:creeper", 12.0D, true), "a walk goes on while a walker is over 12 blocks off");
		check(!TravelStops.farOff("minecraft:zombie", 15.0D, false), "a dig has no far mobs: it looks 12 blocks around");
		for (String type : List.of("minecraft:phantom", "minecraft:enderman", "minecraft:warden", "minecraft:skeleton", "minecraft:witch", "minecraft:blaze"))
			check(!TravelStops.farOff(type, 15.0D, true) && !TravelStops.ON_FOOT.contains(type), type + " is never passed");
		check(!TravelStops.ON_FOOT.contains("minecraft:spider") && !TravelStops.ON_FOOT.contains("minecraft:slime") && !TravelStops.ON_FOOT.contains("minecraft:drowned"),
				"climbers, hoppers and swimmers have ways the path search does not see");
	}

	private static void check(boolean value, String reason) {
		if (!value) throw new AssertionError(reason);
		assertions++;
	}

	/** Instincts arm: which mob that would stop a trip the body fights through instead. */
	private static void verifyBeatable() {
		check(TravelStops.beatable("minecraft:zombie", 0, true, 20.0F, 8.0F, 3.0D), "a lone zombie, sword held, full health: fought");
		check(TravelStops.beatable("minecraft:spider", 0, true, 20.0F, 8.0F, 2.0D), "a lone spider: fought");
		check(TravelStops.beatable("minecraft:husk", 0, true, 20.0F, 8.0F, 3.0D) && TravelStops.beatable("minecraft:zombie_villager", 0, true, 20.0F, 8.0F, 3.0D), "zombie kin: fought");
		check(!TravelStops.beatable("minecraft:skeleton", 0, true, 20.0F, 8.0F, 3.0D), "a ranged mob still stops the trip");
		check(!TravelStops.beatable("minecraft:creeper", 0, true, 20.0F, 8.0F, 3.0D), "a creeper still stops the trip");
		check(TravelStops.fightsAngryEnderman("minecraft:enderman", true, true, 20.0F, 8.0F, 7.0D), "an angry enderman, sword held, full health: fought (it teleports, so it cannot be outrun)");
		check(!TravelStops.fightsAngryEnderman("minecraft:enderman", false, true, 20.0F, 8.0F, 7.0D), "a calm enderman is left alone");
		check(!TravelStops.fightsAngryEnderman("minecraft:enderman", true, false, 20.0F, 8.0F, 7.0D), "no sword or axe: the trip stops as before");
		check(TravelStops.fightsAngryEnderman("minecraft:enderman", true, true, 13.0F, 8.0F, 7.0D), "unarmoured, after its first 7-point hit: still fought, not stopped");
		check(!TravelStops.fightsAngryEnderman("minecraft:enderman", true, true, 6.0F, 2.0F, 7.0D), "under one of its hits: the trip stops as before");
		check(!TravelStops.fightsAngryEnderman("minecraft:enderman", true, true, 9.0F, 10.0F, 7.0D), "at or under minHealth: the trip stops as before");
		check(!TravelStops.fightsAngryEnderman("minecraft:zombie", true, true, 20.0F, 8.0F, 3.0D), "only an enderman");
		check(!TravelStops.beatable("minecraft:drowned", 0, true, 20.0F, 8.0F, 3.0D), "a drowned (maybe a trident) still stops the trip");
		check(!TravelStops.beatable("minecraft:zombie", 1, true, 20.0F, 8.0F, 3.0D), "a second hostile in view makes a pack: stop");
		check(!TravelStops.beatable("minecraft:zombie", 0, false, 20.0F, 8.0F, 3.0D), "no sword or axe in the hotbar: stop");
		check(!TravelStops.beatable("minecraft:zombie", 0, true, 8.0F, 8.0F, 2.0D), "health at minHealth: stop");
		check(!TravelStops.beatable("minecraft:zombie", 0, true, 9.0F, 8.0F, 3.0D), "three of its hits would kill: stop");
		check(!TravelStops.beatable("minecraft:zombie", 0, true, 20.0F, 8.0F, 0.0D), "no hit estimate: stop");
	}
}
