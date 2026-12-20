package dev.agaminggod.mineagen.pov;

import java.util.Objects;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;

/** A vanilla client opens a book from its own hand, which holds something else, so this sends the agent's stack. */
public record AgentPovBookPayload(long sessionId, InteractionHand hand, int slot, ItemStack book) implements CustomPacketPayload {
	public static final Type<AgentPovBookPayload> TYPE = new Type<>(
			Identifier.fromNamespaceAndPath("mineagen", "agent_pov_book")
	);
	public static final StreamCodec<RegistryFriendlyByteBuf, AgentPovBookPayload> CODEC = StreamCodec.composite(
			ByteBufCodecs.LONG, AgentPovBookPayload::sessionId,
			PovPayloads.enumCodec(InteractionHand.values()), AgentPovBookPayload::hand,
			ByteBufCodecs.VAR_INT, AgentPovBookPayload::slot,
			ItemStack.OPTIONAL_STREAM_CODEC, AgentPovBookPayload::book,
			AgentPovBookPayload::new
	);

	public AgentPovBookPayload {
		hand = Objects.requireNonNull(hand, "hand must not be null");
		book = Objects.requireNonNull(book, "book must not be null").copy();
	}

	@Override
	public Type<AgentPovBookPayload> type() {
		return TYPE;
	}
}
