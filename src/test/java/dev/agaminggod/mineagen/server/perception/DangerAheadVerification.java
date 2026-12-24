package dev.agaminggod.mineagen.server.perception;

import static dev.agaminggod.mineagen.verification.Verify.check;

import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * The numbers the body reacts to: when an arrow or fireball lands, where a walk leaves the ground, what lies ahead, how
 * dangerous a mob is. Each is compared with a second, plainer way of working it out.
 */
public final class DangerAheadVerification {
	private static int assertions;

	private DangerAheadVerification() {
	}

	public static int verify() {
		assertions = 0;
		verifyImpactTimes();
		verifyFlightPathGivenToTerrain();
		verifyArrowsAsTold();
		verifyVoidWalks();
		verifyGroundAhead();
		verifyRiskScores();
		return assertions;
	}

	private static final int SUBSTEPS = 40;

	/** The tick at which a projectile flown in small steps first enters the moving player's box, or NaN within 2 s. */
	private static double flownImpact(Vec3 position, Vec3 velocity, AABB player, Vec3 walk, boolean fireball) {
		Vec3 at = position, v = velocity;
		for (int tick = 0; tick < 40; tick++) {
			if (fireball) v = v.add(v.normalize().scale(0.1D)).scale(0.95D);
			for (int part = 0; part <= SUBSTEPS; part++) {
				double share = (double) part / SUBSTEPS, now = tick + share;
				if (player.move(walk.x * now, 0.0D, walk.z * now).contains(at.add(v.scale(share)))) return now * 0.05D;
			}
			at = at.add(v);
			if (!fireball) v = v.scale(0.99D).add(0.0D, -0.05D, 0.0D);
		}
		return Double.NaN;
	}

	private static void verifyImpactTimes() {
		Random random = new Random(20L);
		int hits = 0, misses = 0;
		for (int i = 0; i < 700; i++) {
			// Off the origin, so a mixed-up sign or axis cannot cancel out.
			Vec3 feet = new Vec3(random.nextInt(400) - 200.5D, 60.0D + random.nextInt(20), random.nextInt(400) - 200.5D);
			AABB player = new AABB(feet.x - 0.3D, feet.y, feet.z - 0.3D, feet.x + 0.3D, feet.y + 1.8D, feet.z + 0.3D);
			boolean fireball = i % 2 == 0;
			double angle = random.nextDouble() * Math.PI * 2.0D, range = 2.0D + random.nextDouble() * 16.0D;
			Vec3 from = feet.add(Math.cos(angle) * range, random.nextDouble() * 6.0D - 1.0D, Math.sin(angle) * range);
			Vec3 aim = player.getCenter().add(random.nextGaussian() * 0.5D, random.nextGaussian() * 0.6D, random.nextGaussian() * 0.5D);
			Vec3 velocity = aim.subtract(from).normalize().scale(fireball ? 0.3D + random.nextDouble() : 1.0D + random.nextDouble() * 2.0D);
			Vec3 walk = new Vec3(random.nextGaussian() * 0.12D, 0.0D, random.nextGaussian() * 0.12D);
			double margin = random.nextDouble() * 0.3D;
			if (player.getCenter().subtract(from).dot(velocity.subtract(walk)) <= 0.0D) continue;
			double told = ProjectilePerception.impactSeconds(from, velocity, player, walk, fireball, margin);
			// A graze is decided by rounding, so only clear hits and clear misses are held to an answer.
			double surely = flownImpact(from, velocity, player.inflate(margin - 0.05D), walk, fireball);
			double perhaps = flownImpact(from, velocity, player.inflate(margin + 0.05D), walk, fireball);
			String shot = (fireball ? "fireball" : "arrow") + " " + i + " from " + from + " at " + velocity + ": told " + told + ", flown "
					+ perhaps + " to " + surely;
			if (Double.isFinite(surely)) {
				hits++;
				check(told >= perhaps - 0.003D && told <= surely + 0.003D, "the warning names the moment it lands, " + shot);
			} else if (Double.isNaN(perhaps)) {
				misses++;
				check(Double.isNaN(told), "a shot that passes by is no hit, " + shot);
			}
			assertions++;
		}
		check(hits > 150 && misses > 60, "the shots both hit and miss: " + hits + " and " + misses);
		AABB body = new AABB(-0.3D, 0.0D, -0.3D, 0.3D, 1.8D, 0.3D);
		check(ProjectilePerception.impactSeconds(new Vec3(0.1D, 1.0D, 0.2D), new Vec3(0.0D, 0.0D, -1.0D), body, Vec3.ZERO, false, 0.0D) == 0.0D,
				"a shot already inside the body lands now");
		assertions += 2;
	}

	/** Walls are looked up where the shot really flies, not where it is relative to a walking player. */
	private static void verifyFlightPathGivenToTerrain() {
		for (boolean fireball : new boolean[] {false, true}) {
			AABB player = new AABB(9.7D, 64.0D, -20.3D, 10.3D, 65.8D, -19.7D);
			Vec3 from = new Vec3(2.0D, 65.5D, -12.0D), velocity = fireball ? new Vec3(0.926D, -0.06D, -0.76D) : new Vec3(0.95D, 0.22D, -0.74D), walk = new Vec3(0.11D, 0.0D, 0.07D);
			List<Vec3[]> asked = new ArrayList<>();
			double told = ProjectilePerception.impactSeconds(from, velocity, player, walk, fireball, 0.3D, (a, b) -> asked.add(new Vec3[] {a, b}));
			check(Double.isFinite(told) && asked.size() == (int) Math.floor(told / 0.05D) + 1 && asked.size() > 5,
					"one stretch of flight a tick up to the hit: " + asked.size() + " for " + told + " s");
			Vec3 at = from, v = velocity;
			for (int tick = 0; tick < asked.size(); tick++) {
				if (fireball) v = v.add(v.normalize().scale(0.1D)).scale(0.95D);
				check(asked.get(tick)[0].distanceTo(at) < 1.0E-9D, "stretch " + tick + " starts where the shot is");
				Vec3 end = tick == asked.size() - 1 ? at.add(v.scale(told / 0.05D - tick)) : at.add(v);
				check(asked.get(tick)[1].distanceTo(end) < 1.0E-9D, "stretch " + tick + " ends where the shot is a tick later, or at the body");
				at = at.add(v);
				if (!fireball) v = v.scale(0.99D).add(0.0D, -0.05D, 0.0D);
				assertions += 2;
			}
			assertions++;
		}
	}

	/** Every fact about an arrow on its way reaches the AI under its name; "new" and "imminentNew" only when true. */
	private static void verifyArrowsAsTold() {
		for (int facts = 0; facts < 16; facts++) {
			boolean damaging = (facts & 1) != 0, fresh = (facts & 2) != 0, imminent = (facts & 4) != 0, blockable = (facts & 8) != 0;
			var entry = new ProjectilePerception.Entry("id" + facts, "minecraft:arrow", -30.0D - facts, 0.25D * facts, damaging, fresh, imminent, blockable);
			var other = new ProjectilePerception.Entry("other", "minecraft:trident", 5.0D, 1.5D, !damaging, false, false, !blockable);
			var told = ProjectilePerception.toJson(new ProjectilePerception.Snapshot(List.of(entry, other), java.util.Set.of()));
			String wanted = "[{\"uuid\":\"id" + facts + "\",\"type\":\"minecraft:arrow\",\"bearing\":" + (-30.0D - facts) + ",\"etaSeconds\":" + 0.25D * facts
					+ ",\"damaging\":" + damaging + ",\"shieldBlockable\":" + blockable + (fresh ? ",\"new\":true" : "") + (imminent ? ",\"imminentNew\":true" : "")
					+ "},{\"uuid\":\"other\",\"type\":\"minecraft:trident\",\"bearing\":5.0,\"etaSeconds\":1.5,\"damaging\":" + !damaging + ",\"shieldBlockable\":" + !blockable + "}]";
			check(com.google.gson.JsonParser.parseString(wanted).equals(told), "arrows as told: " + told);
			assertions++;
		}
	}

	private static void verifyVoidWalks() {
		Random random = new Random(21L);
		int stopped = 0, free = 0;
		for (int i = 0; i < 600; i++) {
			long seed = random.nextLong();
			VoidEdge.Columns columns = (x, z) -> new Random(seed ^ x * 341873128712L ^ z * 132897987541L).nextInt(100) < 72;
			double x = random.nextDouble() * 40.0D - 20.0D, z = random.nextDouble() * 40.0D - 20.0D;
			float forward = random.nextInt(3) - 1, strafe = random.nextInt(3) - 1, yaw = random.nextFloat() * 360.0F - 180.0F;
			double speed = random.nextDouble() * 0.3D;
			double[] told = VoidEdge.scan(x, z, forward, strafe, yaw, speed, columns);
			double[] walked = null;
			if (forward != 0.0F || strafe != 0.0F) {
				// The keys turn the walk away from the view: strafe is to the left.
				double heading = Math.toRadians(yaw) - Math.atan2(strafe, forward);
				double reach = 0.5D + 3.0D * Math.max(speed, 0.1D);
				for (int step = 1; walked == null; step++) {
					double distance = Math.min(reach, 0.2D * step);
					double px = x - Math.sin(heading) * distance, pz = z + Math.cos(heading) * distance;
					boolean held = false;
					for (int cx = Mth.floor(px - 0.299D); cx <= Mth.floor(px + 0.299D); cx++)
						for (int cz = Mth.floor(pz - 0.299D); cz <= Mth.floor(pz + 0.299D); cz++) held |= !columns.voidAt(cx, cz);
					if (!held) walked = new double[] {px, pz};
					else if (distance >= reach) break;
				}
			}
			String walk = "walk " + i + " yaw " + yaw + " keys " + forward + "," + strafe;
			check((told == null) == (walked == null), "stopped only where the whole body is over the void, " + walk);
			if (told == null) free++;
			else {
				stopped++;
				check(Math.hypot(told[0] - walked[0], told[1] - walked[1]) < 1.0E-6D, "the void cell named is the one walked into, " + walk);
			}
			assertions++;
		}
		check(stopped > 100 && free > 100, "the walks both stop and go on: " + stopped + " and " + free);
		check(VoidEdge.scan(0.5D, 0.5D, 0.07F, 0.0F, 0.0F, 0.0D, (x, z) -> true) != null, "a light push on the key still walks off");
		assertions += 2;
	}

	/** One column ahead: its kind at the surface and the height of the surface over the floor the walk starts on. */
	private record Ahead(DropAhead.Kind kind, double top) {
		static Ahead floor(double top) { return new Ahead(DropAhead.Kind.SOLID, top); }

		DropAhead.Cell at(int up) {
			if (kind == DropAhead.Kind.UNKNOWN) return DropAhead.Cell.UNKNOWN;
			int surface = Mth.ceil(top) - 1;
			// A fence is one cell whose top stands half a block over it.
			if (kind == DropAhead.Kind.SOLID && top == 1.5D) surface = 0;
			if (up > surface) return DropAhead.Cell.OPEN;
			if (up < surface) return new DropAhead.Cell(DropAhead.Kind.SOLID, 1.0D);
			return new DropAhead.Cell(kind, top - surface);
		}
	}

	private static final Ahead FLAT = Ahead.floor(0.0D), DEEP = Ahead.floor(-60.0D), UNSEEN = new Ahead(DropAhead.Kind.UNKNOWN, 0.0D);

	private static void ahead(String status, int cell, Double drop, boolean atLeast, Ahead... lane) {
		ahead(status, cell, drop, atLeast, DropAhead.NO_VOID, lane);
	}

	/** Walks the lane in all four directions; past its end the floor goes on flat. */
	private static void ahead(String status, int cell, Double drop, boolean atLeast, DropAhead.VoidProbe voids, Ahead... lane) {
		for (int turn = 0; turn < 4; turn++) {
			int dx = new int[] {0, -1, 0, 1}[turn], dz = new int[] {1, 0, -1, 0}[turn];
			DropAhead.Cells cells = (x, y, z) -> {
				int along = (x - 30) * dx + (z + 7) * dz;
				return (along >= 1 && along <= lane.length ? lane[along - 1] : FLAT).at(y - 64);
			};
			JsonObject fact = GroundAhead.scan(cells, 30.5D, 64.0D, -6.5D, turn * 90.0F, voids);
			String said = fact + " for " + status + " in cell " + cell + " facing " + turn * 90;
			check(fact.get("status").getAsString().equals(status), "what lies ahead: " + said);
			double at = fact.get("at").getAsDouble();
			check(cell == 0 ? at == DropAhead.RANGE : at >= cell - 0.5D && at <= cell - 0.25D, "how far ahead: " + said);
			check(drop == null ? !fact.has("drop") : Math.abs(fact.get("drop").getAsDouble() - drop) < 1.0E-9D, "how deep: " + said);
			check(fact.has("atLeast") == atLeast, "whether the bottom was seen: " + said);
			assertions += 4;
		}
	}

	private static void verifyGroundAhead() {
		DropAhead.Kind lava = DropAhead.Kind.LAVA, water = DropAhead.Kind.WATER;
		ahead("clear", 0, null, false, FLAT);
		ahead("clear", 0, null, false, Ahead.floor(1.0D), Ahead.floor(2.0D), Ahead.floor(-1.0D));
		ahead("blocked", 3, null, false, FLAT, FLAT, Ahead.floor(2.0D));
		ahead("blocked", 2, null, false, FLAT, Ahead.floor(1.5D));
		// A three-block fall is no drop, and the floor goes on from down there.
		ahead("clear", 0, null, false, Ahead.floor(-3.0D), Ahead.floor(-2.0D), Ahead.floor(-1.0D));
		ahead("blocked", 2, null, false, Ahead.floor(-3.0D));
		ahead("drop", 2, 4.0D, false, FLAT, Ahead.floor(-4.0D));
		ahead("drop", 7, 4.5D, false, FLAT, FLAT, FLAT, FLAT, FLAT, FLAT, Ahead.floor(-4.5D));
		// The step up counts: three below the start is four below the step.
		ahead("drop", 2, 4.0D, false, Ahead.floor(1.0D), Ahead.floor(-3.0D));
		ahead("drop", 1, 31.0D, false, Ahead.floor(-31.0D));
		ahead("lava", 2, 0.1D, false, FLAT, new Ahead(lava, -0.1D));
		ahead("water", 1, 2.1D, false, new Ahead(water, -2.1D));
		ahead("lava", 1, null, false, new Ahead(lava, 0.9D));
		ahead("water", 3, null, false, FLAT, FLAT, new Ahead(water, 0.9D));
		ahead("unknown", 2, null, false, FLAT, UNSEEN);
		ahead("unknown", 2, 32.0D, true, FLAT, DEEP);
		ahead("void", 2, null, false, (x, y, z) -> true, FLAT, DEEP);
	}

	private static double risk(double width, double height, double health, double armor, boolean player, double speed, double observed,
			double distance, double damage, boolean ranged, boolean sees, boolean hunting, boolean swelling, double fuse) {
		return RiskModel.score(new RiskModel.Input(width, height, health, armor, player, speed, observed, distance, damage, ranged, sees, hunting,
				swelling, fuse)).risk();
	}

	/** Worked out by hand from the rule in RiskModel's description: a zombie three blocks away is 45. */
	private static void verifyRiskScores() {
		double none = Double.NaN;
		score(45.0D, risk(0.6D, 1.95D, 20.0D, 0.0D, false, 0.23D, 0.0D, 3.0D, 3.0D, false, true, false, false, 0.0D), "a zombie at three blocks");
		score(90.0D, risk(0.6D, 1.95D, 20.0D, 0.0D, false, 0.23D, 0.0D, 0.0D, 3.0D, false, true, false, false, 0.0D), "a zombie at the body");
		score(9.0D, risk(0.6D, 1.95D, 20.0D, 0.0D, false, 0.23D, 0.0D, 27.0D, 3.0D, true, false, false, false, 0.0D), "a far archer that cannot see");
		score(36.0D, risk(0.6D, 1.95D, 20.0D, 0.0D, false, 0.23D, 0.0D, 27.0D, 3.0D, true, true, false, false, 0.0D), "a far archer that sees");
		score(9.0D, risk(0.6D, 1.95D, 20.0D, 0.0D, false, 0.23D, 0.0D, 27.0D, 3.0D, false, true, false, false, 0.0D), "a far zombie that sees");
		score(90.0D, risk(0.6D, 1.95D, 40.0D, 25.0D, false, 0.23D, 0.0D, 3.0D, 3.0D, false, true, false, false, 0.0D), "twice the health in full armour");
		score(90.0D, risk(0.6D, 1.95D, 20.0D, 0.0D, true, 0.4D, 0.0D, 3.0D, 3.0D, false, true, false, false, 0.0D), "a player four times as fast as a walk");
		score(90.0D, risk(0.6D, 1.95D, 20.0D, 0.0D, false, 0.23D, 0.8D, 3.0D, 3.0D, false, true, false, false, 0.0D), "a zombie seen moving four times as fast");
		score(90.0D, risk(0.6D, 1.95D, 20.0D, 0.0D, false, 0.23D, 0.0D, 3.0D, 12.0D, false, true, false, false, 0.0D), "four times the hit");
		score(56.3D, risk(0.6D, 1.95D, 20.0D, 0.0D, false, 0.23D, 0.0D, 3.0D, 3.0D, false, true, true, false, 0.0D), "a zombie hunting the bot");
		score(135.0D, risk(0.6D, 1.95D, 20.0D, 0.0D, false, 0.23D, 0.0D, 3.0D, 3.0D, false, true, false, true, 0.5D), "a creeper halfway to its blast");
		score(180.0D, risk(0.6D, 1.95D, 20.0D, 0.0D, false, 0.23D, 0.0D, 3.0D, 3.0D, false, true, false, true, 7.0D), "a creeper about to blast");
		score(27.7D, risk(1.2D, 3.9D, 20.0D, 0.0D, false, 0.23D, 0.0D, 3.0D, 3.0D, false, true, false, false, 0.0D), "a mob four times as large");
		score(238.3D, risk(0.0D, 1.95D, 20.0D, 0.0D, false, 0.23D, 0.0D, 3.0D, 3.0D, false, true, false, false, 0.0D), "a mob without a size");
		score(10.1D, risk(0.6D, 1.95D, 20.0D, 0.0D, false, 0.0D, 0.0D, 3.0D, 3.0D, false, true, false, false, 0.0D), "a mob that stands still");
		score(10.1D, risk(0.6D, 1.95D, 20.0D, 0.0D, false, 0.23D, 0.0D, 3.0D, 0.0D, false, true, false, false, 0.0D), "a mob that hits for nothing");
		score(45.0D, risk(none, none, none, none, false, none, none, 3.0D, none, false, true, false, false, 0.0D), "a mob nothing is known about");
	}

	private static void score(double expected, double told, String mob) {
		check(Math.abs(told - expected) < 0.051D, mob + " scores " + expected + ", not " + told);
		assertions++;
	}
}
