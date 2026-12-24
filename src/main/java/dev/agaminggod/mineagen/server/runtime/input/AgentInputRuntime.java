package dev.agaminggod.mineagen.server.runtime.input;

import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.server.AgentManager;
import dev.agaminggod.mineagen.server.WorldMemory;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ShieldItem;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class AgentInputRuntime {
	private static final Logger LOGGER = LoggerFactory.getLogger(AgentInputRuntime.class);
	private static final Map<MinecraftServer, LeasedServerInputController> CONTROLLERS = WorldMemory.perWorld(new WeakHashMap<>());
	private static final Map<ServerPlayer, ShieldHold> SHIELDS = WorldMemory.perLife();

	private AgentInputRuntime() {
	}

	/** The explicit shield command owns one continuous vanilla use, including while a reflex aims it. */
	public static final class ShieldHold {
		private final ItemStack stack;
		private final InteractionHand hand;
		private final int started;

		private ShieldHold(ServerPlayer player, InteractionHand hand, ItemStack stack) {
			this.hand = hand;
			this.stack = stack;
			started = player.tickCount - player.getTicksUsingItem();
		}

		public boolean active(ServerPlayer player) {
			return SHIELDS.get(player) == this && player.isAlive() && player.isUsingItem()
					&& player.getUsedItemHand() == hand && player.getUseItem() == stack
					&& player.getItemInHand(hand) == stack && stack.getItem() instanceof ShieldItem
					&& player.tickCount - player.getTicksUsingItem() == started;
		}

		public void release(ServerPlayer player) {
			boolean held = active(player);
			SHIELDS.remove(player, this);
			if (held) player.stopUsingItem();
		}
	}

	public static ShieldHold holdShield(ServerPlayer player, InteractionHand hand, ItemStack stack) {
		ShieldHold hold = new ShieldHold(player, hand, stack);
		SHIELDS.put(player, hold);
		return hold;
	}

	static boolean shieldHeld(ServerPlayer player) {
		ShieldHold hold = SHIELDS.get(player);
		return hold != null && hold.active(player);
	}

	static void revokeShield(ServerPlayer player) {
		ShieldHold hold = SHIELDS.get(player);
		if (hold != null) hold.release(player);
	}

	public static synchronized LeasedServerInputController controller(MinecraftServer server) {
		AgentManager manager = AgentManager.get(server);
		return CONTROLLERS.computeIfAbsent(server, ignored -> new LeasedServerInputController(new CarpetInputStateSink(manager)));
	}

	public static synchronized Optional<LeasedServerInputController> existingController(MinecraftServer server) {
		return Optional.ofNullable(CONTROLLERS.get(
				java.util.Objects.requireNonNull(server, "server must not be null")
		));
	}

	public static LeasedServerInputController controller(ServerPlayer player) {
		return controller(player.level().getServer());
	}

	public static AgentId requireAgentId(ServerPlayer player) {
		return findAgentId(player).orElseThrow(
				() -> new AgentDomainException("AGENT_PLAYER_MISSING", "Player is not backed by a Mineagen agent")
		);
	}

	public static Optional<AgentId> findAgentId(ServerPlayer player) {
		return AgentManager.get(player.level().getServer()).records().stream()
				.filter(record -> record.entityUuid().filter(player.getUUID()::equals).isPresent())
				.map(record -> record.agentId())
				.findFirst();
	}

	public static void clear(ServerPlayer player) {
		findAgentId(player).ifPresent(agentId -> clear(player.level().getServer(), agentId));
	}

	public static synchronized void clear(MinecraftServer server, AgentId agentId) {
		LeasedServerInputController controller = CONTROLLERS.get(
				java.util.Objects.requireNonNull(server, "server must not be null")
		);
		if (controller != null) controller.clear(java.util.Objects.requireNonNull(agentId, "agentId must not be null"));
	}

	public static synchronized void tick(MinecraftServer server) {
		LeasedServerInputController controller = CONTROLLERS.get(
				java.util.Objects.requireNonNull(server, "server must not be null")
		);
		if (controller != null) tickController(controller);
	}

	static void tickController(LeasedServerInputController controller) {
		try {
			controller.tick();
		} catch (RuntimeException failure) {
			LOGGER.error("Agent input tick failed; retained inputs will retry on the next server tick", failure);
		}
	}

	public static synchronized void release(MinecraftServer server) {
		CONTROLLERS.remove(server);
	}
}
