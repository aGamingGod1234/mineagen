package dev.agaminggod.mineagen.server.perception;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.mixin.AbstractArrowInvoker;
import dev.agaminggod.mineagen.world.LoadedKinds;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Visible flight geometry only. This informs the model and never steers the body. */
public final class ProjectilePerception {
	public static final double RANGE = 32.0D;
	public static final double WARNING_SECONDS = 2.0D;
	public static final double IMMINENT_SECONDS = 0.5D;
	/** Vanilla grows the struck entity's box by this margin when testing a projectile's path (ProjectileUtil), so a shot
	 * grazing that close still lands. */
	public static final double HIT_MARGIN = net.minecraft.world.entity.projectile.ProjectileUtil.DEFAULT_ENTITY_HIT_RESULT_MARGIN;
	private static final Set<String> TYPES = Set.of("minecraft:arrow", "minecraft:spectral_arrow", "minecraft:trident", "minecraft:fireball", "minecraft:small_fireball", "minecraft:dragon_fireball");
	private static final Snapshot EMPTY = new Snapshot(List.of(), Set.of());
	public record Entry(String uuid, String type, double bearing, double etaSeconds, boolean damaging, boolean fresh, boolean imminentFresh, boolean shieldBlockable) {
		public Entry(String uuid, String type, double bearing, double etaSeconds, boolean damaging, boolean fresh, boolean imminentFresh) {
			this(uuid, type, bearing, etaSeconds, damaging, fresh, imminentFresh, ProjectilePerception.shieldBlockable(type, false));
		}
	}
	public record Snapshot(List<Entry> entries, Set<String> signalKeys) {}
	private record Tracked(long tick, Snapshot snapshot) {}
	private final Map<AgentId, Tracked> latest = new HashMap<>();
	private final Map<AgentId, Set<String>> raised = new HashMap<>();

	public synchronized Snapshot sample(AgentId id, ServerPlayer agent) {
		long tick = agent.level().getGameTime();
		Tracked cached = latest.get(id);
		if (cached != null && cached.tick() == tick) return cached.snapshot();
		long started = PerceptionTiming.start();
		List<Projectile> nearby = LoadedKinds.near(agent.level(), Projectile.class, agent.getBoundingBox().inflate(RANGE), Projectile::isAlive);
		Set<String> signals = raised.get(id);
		if (nearby.isEmpty()) {
			if (signals != null && !signals.isEmpty()) signals.clear();
			latest.put(id, new Tracked(tick, EMPTY));
			PerceptionTiming.recordTick("projectiles", tick, started);
			return EMPTY;
		}
		if (signals == null) {
			signals = new HashSet<>();
			raised.put(id, signals);
		}
		Set<String> living = null;
		List<Entry> entries = null;
		ObservationVisibility.Frame visibility = null;
		for (Projectile projectile : nearby) {
			if (projectile.getOwner() == agent) continue;
			String type = RegistryIds.entityTypeId(projectile.getType());
			if (!supported(type)
					|| !flying(projectile instanceof AbstractArrow arrow && ((AbstractArrowInvoker) arrow).mineagen$isInGround(), projectile.getDeltaMovement())) continue;
			boolean fireball = type.contains("fireball");
			double eta = impactSeconds(projectile.position(), projectile.getDeltaMovement(), agent.getBoundingBox(), agent.getDeltaMovement(), fireball, HIT_MARGIN);
			if (!Double.isFinite(eta)) continue;
			if (visibility == null) visibility = ObservationVisibility.frame(agent.level(), agent);
			if (!visibility.canSeeEntity(projectile)) continue;
			eta = impactSeconds(projectile.position(), projectile.getDeltaMovement(), agent.getBoundingBox(), agent.getDeltaMovement(),
					fireball, HIT_MARGIN,
					// Ground still being made is not known to stop it.
					(from, to) -> !ObservationVisibility.hasLoadedSightPath(agent.level(), from, to) || agent.level().clip(new ClipContext(from, to, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, projectile))
							.getType() == HitResult.Type.MISS);
			if (!Double.isFinite(eta)) continue;
			String uuid = projectile.getUUID().toString();
			if (living == null) living = new HashSet<>();
			living.add(uuid + ".incoming");
			living.add(uuid + ".imminent");
			boolean fresh = signals.add(uuid + ".incoming");
			boolean imminentFresh = eta <= IMMINENT_SECONDS && signals.add(uuid + ".imminent");
			Vec3 delta = projectile.position().subtract(agent.position());
			double bearing = net.minecraft.util.Mth.wrapDegrees(Math.toDegrees(Math.atan2(-delta.x, delta.z)) - agent.getYRot());
			var resistance = agent.getEffect(MobEffects.RESISTANCE);
			boolean piercing = projectile instanceof AbstractArrow arrow && arrow.getPierceLevel() > 0;
			boolean damaging = damaging(agent.getAbilities().invulnerable || agent.isSpectator(), resistance == null ? -1 : resistance.getAmplifier(), agent.hasEffect(MobEffects.FIRE_RESISTANCE), type)
					&& !shieldBlocks(agent.isBlocking(), agent.getViewVector(1.0F), delta, type, piercing);
			if (entries == null) entries = new ArrayList<>();
			entries.add(new Entry(uuid, type, Math.round(bearing), Math.round(eta * 100.0D) / 100.0D, damaging, fresh, imminentFresh, shieldBlockable(type, piercing)));
		}
		if (entries == null) {
			if (!signals.isEmpty()) signals.clear();
			latest.put(id, new Tracked(tick, EMPTY));
			PerceptionTiming.recordTick("projectiles", tick, started);
			return EMPTY;
		}
		signals.retainAll(living);
		entries.sort(Comparator.comparingDouble(Entry::etaSeconds));
		Snapshot snapshot = new Snapshot(List.copyOf(entries.subList(0, Math.min(8, entries.size()))), Set.copyOf(signals));
		latest.put(id, new Tracked(tick, snapshot));
		PerceptionTiming.recordTick("projectiles", tick, started);
		return snapshot;
	}

	public synchronized void retain(Set<AgentId> ids) {
		latest.keySet().retainAll(ids);
		raised.keySet().retainAll(ids);
	}

	public static boolean supported(String type) { return TYPES.contains(type); }

	public static boolean damaging(boolean invulnerable, int resistanceAmplifier, boolean fireResistant, String type) {
		return !invulnerable && resistanceAmplifier < 4 && !(fireResistant && "minecraft:small_fireball".equals(type));
	}

	public static boolean flying(boolean inGround, Vec3 velocity) {
		return !inGround && velocity.lengthSqr() >= 0.01D;
	}

	public static boolean shieldBlocks(boolean blocking, Vec3 facing, Vec3 projectileOffset, String type, boolean piercing) {
		// A shield stops frontal direct hits; a ghast fireball still explodes around it and a dragon fireball still leaves its cloud.
		return blocking && shieldBlockable(type, piercing)
				&& facing.x * projectileOffset.x + facing.z * projectileOffset.z > 0.0D;
	}

	public static boolean shieldBlockable(String type, boolean piercing) {
		return supported(type) && !piercing && !"minecraft:fireball".equals(type) && !"minecraft:dragon_fireball".equals(type);
	}

	/** Short swept-flight estimate, using vanilla air drag, gravity and fireball acceleration, relative to the player's current motion. */
	public static double impactSeconds(Vec3 position, Vec3 velocity, AABB player, Vec3 playerVelocity, boolean fireball, double radius) {
		return impactSeconds(position, velocity, player, playerVelocity, fireball, radius, null);
	}

	public static double impactSeconds(Vec3 position, Vec3 velocity, AABB player, Vec3 playerVelocity, boolean fireball, double radius,
			BiPredicate<Vec3, Vec3> clearFlight) {
		double vx = velocity.x, vy = velocity.y, vz = velocity.z;
		if (vx * vx + vy * vy + vz * vz < 0.01D) return Double.NaN;
		double pvx = playerVelocity.x, pvz = playerVelocity.z;
		double rx = vx - pvx, ry = vy, rz = vz - pvz;
		if (rx * rx + ry * ry + rz * rz < 0.000001D) return Double.NaN;
		double cx = (player.minX + player.maxX) * 0.5D, cy = (player.minY + player.maxY) * 0.5D, cz = (player.minZ + player.maxZ) * 0.5D;
		double px = position.x, py = position.y, pz = position.z;
		if ((cx - px) * rx + (cy - py) * ry + (cz - pz) * rz <= 0.0D) return Double.NaN;

		double pad = Math.max(0.0D, radius);
		double minX = player.minX - pad, minY = player.minY - pad, minZ = player.minZ - pad;
		double maxX = player.maxX + pad, maxY = player.maxY + pad, maxZ = player.maxZ + pad;

		int maxTicks = (int) (WARNING_SECONDS * 20);
		for (int tick = 0; tick < maxTicks; tick++) {
			if (fireball) {
				double vLen = Math.sqrt(vx * vx + vy * vy + vz * vz);
				double scale = vLen > 1.0E-4D ? (1.0D + 0.1D / vLen) * 0.95D : 0.95D;
				vx *= scale; vy *= scale; vz *= scale;
			}
			double dx = vx - pvx, dy = vy, dz = vz - pvz;
			double nx = px + dx, ny = py + dy, nz = pz + dz;
			if (px >= minX && px < maxX && py >= minY && py < maxY && pz >= minZ && pz < maxZ) return tick * 0.05D;
			double hitT = segmentBoxHitT(px, py, pz, dx, dy, dz, minX, minY, minZ, maxX, maxY, maxZ);
			if (clearFlight != null) {
				// Translate relative player-space geometry back to the projectile's actual world flight before tracing terrain.
				double mx = pvx * tick, mz = pvz * tick;
				double frac = hitT >= 0.0D ? hitT : 1.0D;
				double hx = px + dx * frac, hy = py + dy * frac, hz = pz + dz * frac;
				double endScale = tick + frac;
				if (!clearFlight.test(new Vec3(px + mx, py, pz + mz), new Vec3(hx + pvx * endScale, hy, hz + pvz * endScale))) {
					return Double.NaN;
				}
			}
			if (hitT >= 0.0D) return (tick + hitT) * 0.05D;
			px = nx; py = ny; pz = nz;
			if (!fireball) {
				vx *= 0.99D;
				vy = vy * 0.99D - 0.05D;
				vz *= 0.99D;
			}
		}
		return Double.NaN;
	}

	/** Exact slab intersection returning t in [0, 1] for segment P + t*D against [min, max], or -1.0 if miss. */
	private static double segmentBoxHitT(double px, double py, double pz, double dx, double dy, double dz,
			double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
		double tMin = 0.0D, tMax = 1.0D;
		if (Math.abs(dx) < 1.0E-7D) {
			if (px < minX || px > maxX) return -1.0D;
		} else {
			double inv = 1.0D / dx;
			double t1 = (minX - px) * inv, t2 = (maxX - px) * inv;
			if (t1 > t2) { double tmp = t1; t1 = t2; t2 = tmp; }
			if (t1 > tMin) tMin = t1;
			if (t2 < tMax) tMax = t2;
			if (tMin > tMax) return -1.0D;
		}
		if (Math.abs(dy) < 1.0E-7D) {
			if (py < minY || py > maxY) return -1.0D;
		} else {
			double inv = 1.0D / dy;
			double t1 = (minY - py) * inv, t2 = (maxY - py) * inv;
			if (t1 > t2) { double tmp = t1; t1 = t2; t2 = tmp; }
			if (t1 > tMin) tMin = t1;
			if (t2 < tMax) tMax = t2;
			if (tMin > tMax) return -1.0D;
		}
		if (Math.abs(dz) < 1.0E-7D) {
			if (pz < minZ || pz > maxZ) return -1.0D;
		} else {
			double inv = 1.0D / dz;
			double t1 = (minZ - pz) * inv, t2 = (maxZ - pz) * inv;
			if (t1 > t2) { double tmp = t1; t1 = t2; t2 = tmp; }
			if (t1 > tMin) tMin = t1;
			if (t2 < tMax) tMax = t2;
			if (tMin > tMax) return -1.0D;
		}
		return tMin;
	}

	public static JsonArray toJson(Snapshot snapshot) {
		if (snapshot.entries().isEmpty()) return null;
		JsonArray rows = new JsonArray();
		for (Entry entry : snapshot.entries()) {
			JsonObject row = new JsonObject();
			row.addProperty("uuid", entry.uuid()); row.addProperty("type", entry.type());
			row.addProperty("bearing", entry.bearing()); row.addProperty("etaSeconds", entry.etaSeconds());
			row.addProperty("damaging", entry.damaging());
			row.addProperty("shieldBlockable", entry.shieldBlockable());
			if (entry.fresh()) row.addProperty("new", true);
			if (entry.imminentFresh()) row.addProperty("imminentNew", true);
			rows.add(row);
		}
		return rows;
	}
}
