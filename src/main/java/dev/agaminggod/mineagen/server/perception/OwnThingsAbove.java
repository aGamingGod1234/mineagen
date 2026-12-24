package dev.agaminggod.mineagen.server.perception;

import dev.agaminggod.mineagen.server.Switches;
import dev.agaminggod.mineagen.server.WorldMemory;
import java.util.ArrayDeque;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;

/**
 * Whether a body has something of its own to go back up to: the bed it wakes in, a chest it has
 * opened, or the nearest portal it touched or saw. For
 * dig.steepWhenShort, whose steps nobody walks back up. Only what the body did itself, never a search of the world.
 */
public final class OwnThingsAbove {
	/** Further aside than this the way back is a trip over land, not the way it dug. */
	static final int SAME_WAY_UP = 64;
	static final int CHESTS = 32;

	private record Chest(ResourceKey<Level> dimension, BlockPos at) {
	}

	private static final Map<ServerPlayer, ArrayDeque<Chest>> OPENED = WorldMemory.perBody();

	private OwnThingsAbove() {
	}

	/** The body opened the chest at {@code at}. Server thread only. */
	public static void opened(ServerPlayer player, BlockPos at) {
		if (!Switches.get("dig.steepWhenShort")) return;
		ArrayDeque<Chest> chests = OPENED.computeIfAbsent(player, body -> new ArrayDeque<>());
		Chest chest = new Chest(player.level().dimension(), at.immutable());
		chests.remove(chest);
		chests.addLast(chest);
		if (chests.size() > CHESTS) chests.removeFirst();
	}

	/** Whether its bed, a chest it opened or the portal it remembers lies above {@code level}, no more than {@link #SAME_WAY_UP} aside of {@code from}. */
	public static boolean above(ServerPlayer player, BlockPos from, int level) {
		ResourceKey<Level> here = player.level().dimension();
		ServerPlayer.RespawnConfig bed = player.getRespawnConfig();
		if (bed != null && bed.respawnData().dimension().equals(here) && above(bed.respawnData().pos(), from, level)) return true;
		WalkedRoute.Point portal = RouteMemory.of(player).portal(player);
		if (portal != null && above(new BlockPos(portal.x(), portal.y(), portal.z()), from, level)) return true;
		ArrayDeque<Chest> chests = OPENED.get(player);
		if (chests != null) for (Chest chest : chests) if (chest.dimension().equals(here) && above(chest.at(), from, level)) return true;
		return false;
	}

	static boolean above(BlockPos thing, BlockPos from, int level) {
		return thing.getY() > level && Math.max(Math.abs(thing.getX() - from.getX()), Math.abs(thing.getZ() - from.getZ())) <= SAME_WAY_UP;
	}
}
