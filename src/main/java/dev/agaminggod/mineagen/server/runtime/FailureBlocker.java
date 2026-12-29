package dev.agaminggod.mineagen.server.runtime;

import carpet.script.utils.Tracer;
import com.google.gson.JsonObject;
import dev.agaminggod.mineagen.protocol.ActionType;
import dev.agaminggod.mineagen.server.perception.ObservationVisibility;
import dev.agaminggod.mineagen.world.ReadyChunks;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

/**
 * Adds the concrete blocker the player sees or knows to a failure: distance against reach, the block in the crosshair,
 * or the distance left. Producer text is kept except the GENERIC sentences.
 */
public final class FailureBlocker {
	private static final Set<String> REACH = Set.of("TARGET_TOO_FAR", "TARGET_OUT_OF_RANGE", "SIGN_NOT_REACHABLE");
	private static final Set<String> SIGHT = Set.of("TARGET_NOT_VISIBLE", "TARGET_OBSTRUCTED");
	private static final Set<String> TRAVEL_TIMEOUT = Set.of("ACTION_TIMEOUT", "NAVIGATION_TIMED_OUT");
	private static final Set<ActionType> TRAVEL = Set.of(ActionType.MOVE_TO, ActionType.NAVIGATE_TO, ActionType.TRAVEL_TO);
	// Exact producer sentences that only restate their code; the concrete distance replaces them.
	static final Set<String> GENERIC = Set.of(
			"Attack target is out of reach", "Block interaction target is out of reach", "Block is out of reach",
			"Entity interaction target is out of reach", "Placement hit is out of reach", "Placement target is out of reach",
			"Target menu is out of reach", "Navigation timed out");

	private FailureBlocker() {
	}

	public static String withBlocker(ServerPlayer player, ActionType type, JsonObject arguments, String reasonCode, String message) {
		if (player == null || type == null || arguments == null || reasonCode == null) return message;
		String fact;
		try {
			fact = blocker(player, type, arguments, reasonCode);
		} catch (RuntimeException unavailable) {
			// Arguments without a block target, or a world read that is not possible now: the message stands alone.
			return message;
		}
		return append(message, fact);
	}

	static String append(String message, String fact) {
		String base = message == null ? "" : message;
		if (fact == null || fact.isEmpty() || base.contains(fact)) return base;
		return base.isEmpty() || GENERIC.contains(base) ? fact : base + "; " + fact;
	}

	private static String blocker(ServerPlayer player, ActionType type, JsonObject arguments, String reasonCode) {
		if (reasonCode.equals("PROTECTION_DENIED")) return protectedSpawn(player, arguments);
		if (!arguments.has("x") || !arguments.has("y") || !arguments.has("z")) return "";
		Vec3 eye = player.getEyePosition();
		if (TRAVEL_TIMEOUT.contains(reasonCode) && TRAVEL.contains(type)) {
			Vec3 destination = new Vec3(arguments.get("x").getAsDouble(), arguments.get("y").getAsDouble(), arguments.get("z").getAsDouble());
			return "destination " + metres(player.position().distanceTo(destination)) + "m away";
		}
		BlockPos target = BlockPos.containing(arguments.get("x").getAsDouble(), arguments.get("y").getAsDouble(), arguments.get("z").getAsDouble());
		if (REACH.contains(reasonCode)) {
			return reachFact(Math.sqrt(new AABB(target).distanceToSqr(eye)), player.blockInteractionRange());
		}
		if (SIGHT.contains(reasonCode)) {
			HitResult crosshair = Tracer.rayTrace(player, 1.0F, player.blockInteractionRange(), false);
			BlockPos in = sightBlocker(player.level(), CollisionContext.of(player), eye, target, crosshair, cell -> ReadyChunks.ready(player.level(), cell));
			return in == null ? "" : sightFact(BuiltInRegistries.BLOCK.getKey(player.level().getBlockState(in).getBlock()).toString(), in);
		}
		return "";
	}

	/** Only a dedicated server with an operator protects ground, so in a single-player world this is always empty. */
	private static String protectedSpawn(ServerPlayer player, JsonObject arguments) {
		BlockPos at = arguments.has("x") && arguments.has("y") && arguments.has("z")
				? BlockPos.containing(arguments.get("x").getAsDouble(), arguments.get("y").getAsDouble(), arguments.get("z").getAsDouble())
				: player.blockPosition();
		if (!(player.level().getServer() instanceof DedicatedServer server) || !server.isUnderSpawnProtection(player.level(), at, player)) return "";
		return protectedFact(server.spawnProtectionRadius(), player.level().getRespawnData().pos());
	}

	static String protectedFact(int radius, BlockPos spawn) {
		return "this server lets nobody but its operators dig, build or open anything within " + radius + " blocks of x " + spawn.getX() + ", z " + spawn.getZ()
				+ "; it works further out";
	}

	/** The block between eye and target, only when the crosshair is on it now, its chunk is loaded and no lava is in between. */
	static BlockPos sightBlocker(BlockGetter level, CollisionContext context, Vec3 eye, BlockPos target, HitResult crosshair, Predicate<BlockPos> loaded) {
		BlockHitResult seen = BreakSightline.visibleBlocker(level, context, eye, target, crosshair);
		if (seen == null || !loaded.test(seen.getBlockPos())) return null;
		return ObservationVisibility.lavaBetween(level, eye, seen.getLocation(), seen.getBlockPos()) ? null : seen.getBlockPos();
	}

	static String reachFact(double distance, double reach) {
		return "target " + metres(distance) + "m from eye; reach " + metres(reach) + "m";
	}

	static String sightFact(String blockId, BlockPos first) {
		return blockId + " at " + first.getX() + "," + first.getY() + "," + first.getZ() + " is in the way";
	}

	private static String metres(double value) {
		return String.format(Locale.ROOT, "%.1f", value);
	}
}
