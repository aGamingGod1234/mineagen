package dev.agaminggod.mineagen.server.pov;

import dev.agaminggod.mineagen.compat.McCompat;

import carpet.patches.EntityPlayerMPFake;
import dev.agaminggod.mineagen.pov.AgentPovBookPayload;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundMerchantOffersPacket;
import net.minecraft.network.protocol.game.ClientboundOpenSignEditorPacket;
import net.minecraft.network.protocol.game.ClientboundPlaceGhostRecipePacket;
import net.minecraft.network.protocol.game.ClientboundRecipeBookAddPacket;
import net.minecraft.network.protocol.game.ClientboundRecipeBookRemovePacket;
import net.minecraft.network.protocol.game.ClientboundRecipeBookSettingsPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import dev.agaminggod.mineagen.mixin.MerchantMenuAccessor;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.item.trading.Merchant;
import net.minecraft.world.item.ItemStack;

/**
 * Passes a takeover operator's client the screen packets the server sends only to the agent's Carpet connection
 * (sign editor, merchant offers, recipe book, opened books). The operator's client recipe book shows the agent's
 * for the takeover and is restored from the operator's server book afterwards.
 */
public final class PovUiForwarder {
	/** Merchant offers change as trades are used up; vanilla's client tracks that itself, a mirror cannot. */
	static final int MERCHANT_REFRESH_TICKS = 10;
	/** ServerboundEditBookPacket names the off hand as this inventory slot. */
	static final int OFFHAND_SLOT = 40;

	private PovUiForwarder() {
	}

	public static void observe(ServerPlayer player, Packet<?> packet) {
		if (!forwarded(packet) || !(player instanceof EntityPlayerMPFake)) return;
		MinecraftServer server = player.level().getServer();
		if (!server.isSameThread()) {
			server.execute(() -> observe(player, packet));
			return;
		}
		PovSessionRuntime.takeoverOf(player).ifPresent(session -> {
			ServerPlayer operator = server.getPlayerList().getPlayer(session.operatorId());
			if (operator == null || operator.hasDisconnected()) return;
			if (packet instanceof ClientboundOpenSignEditorPacket editor) sendSign(operator, player, McCompat.signEditorPosition(editor));
			operator.connection.send(packet);
		});
	}

	/** A just-placed sign would reach the operator only after the editor packet, so the block and its text go first. */
	private static void sendSign(ServerPlayer operator, ServerPlayer agent, BlockPos pos) {
		operator.connection.send(new ClientboundBlockUpdatePacket(agent.level(), pos));
		if (agent.level().getBlockEntity(pos) instanceof SignBlockEntity sign) {
			Packet<?> text = sign.getUpdatePacket();
			if (text != null) operator.connection.send(text);
		}
	}

	static boolean forwarded(Packet<?> packet) {
		return packet instanceof ClientboundOpenSignEditorPacket
				|| packet instanceof ClientboundMerchantOffersPacket
				|| packet instanceof ClientboundPlaceGhostRecipePacket
				|| packet instanceof ClientboundRecipeBookAddPacket
				|| packet instanceof ClientboundRecipeBookRemovePacket
				|| packet instanceof ClientboundRecipeBookSettingsPacket;
	}

	public static void bookOpened(ServerPlayer agent, ItemStack book, InteractionHand hand) {
		if (!(agent instanceof EntityPlayerMPFake) || book.isEmpty()) return;
		MinecraftServer server = agent.level().getServer();
		PovSessionRuntime.takeoverOf(agent).ifPresent(session -> {
			ServerPlayer operator = server.getPlayerList().getPlayer(session.operatorId());
			if (operator == null || operator.hasDisconnected() || !ServerPlayNetworking.canSend(operator, AgentPovBookPayload.TYPE)) return;
			ServerPlayNetworking.send(operator, new AgentPovBookPayload(session.id(), hand, bookSlot(hand, agent.getInventory().getSelectedSlot()), book));
		});
	}

	/** The slot BookEditScreen would name for the agent: its selected hotbar slot, or the off hand. */
	static int bookSlot(InteractionHand hand, int selectedSlot) {
		return hand == InteractionHand.MAIN_HAND ? selectedSlot : OFFHAND_SLOT;
	}

	static void showAgentRecipeBook(ServerPlayer operator, ServerPlayer agent) {
		agent.getRecipeBook().sendInitialRecipeBook(operator);
	}

	static void restoreOperatorRecipeBook(ServerPlayer operator) {
		operator.getRecipeBook().sendInitialRecipeBook(operator);
	}

	static void refreshMerchant(ServerPlayer operator, ServerPlayer agent, long gameTime) {
		if (gameTime % MERCHANT_REFRESH_TICKS != 0 || !(agent.containerMenu instanceof MerchantMenu menu)) return;
		Merchant trader = ((MerchantMenuAccessor) menu).mineagen$getTrader();
		// Merchant.openTradingScreen's level argument: a villager's profession level, 1 for every other trader.
		int level = trader instanceof Villager villager ? villager.getVillagerData().level() : 1;
		operator.connection.send(new ClientboundMerchantOffersPacket(menu.containerId, trader.getOffers(), level,
				trader.getVillagerXp(), trader.showProgressBar(), trader.canRestock()));
	}
}
