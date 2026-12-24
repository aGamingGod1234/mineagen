package dev.agaminggod.mineagen.server.voice;

import com.mojang.serialization.Codec;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.core.UUIDUtil;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

/** Each player's own answer, on this world, to "may the agents hear my microphone". No entry means never asked: off. */
public final class VoiceConsentChoices extends SavedData {
	static final Codec<VoiceConsentChoices> CODEC = Codec.unboundedMap(UUIDUtil.STRING_CODEC, Codec.BOOL)
			.xmap(VoiceConsentChoices::new, data -> Map.copyOf(data.choices));
	private static final SavedDataType<VoiceConsentChoices> TYPE = new SavedDataType<>(
			Identifier.fromNamespaceAndPath("mineagen", "voice_consent"), VoiceConsentChoices::new,
			CODEC, DataFixTypes.SAVED_DATA_COMMAND_STORAGE);

	private final Map<UUID, Boolean> choices = new HashMap<>();

	public VoiceConsentChoices() { }

	private VoiceConsentChoices(Map<UUID, Boolean> saved) { choices.putAll(saved); }

	public static VoiceConsentChoices get(MinecraftServer server) {
		return server.overworld().getDataStorage().computeIfAbsent(TYPE);
	}

	public Optional<Boolean> of(UUID playerId) { return Optional.ofNullable(choices.get(playerId)); }

	/** Saves the answer and applies it now. Written at once, so a crash cannot bring an old "on" back. */
	public static void choose(MinecraftServer server, UUID playerId, boolean on) {
		get(server).set(playerId, on);
		if (on) VoiceConsentRegistry.grant(server, playerId);
		else VoiceConsentRegistry.revoke(server, playerId);
		server.overworld().getDataStorage().scheduleSave();
	}

	void set(UUID playerId, boolean on) {
		Objects.requireNonNull(playerId, "playerId must not be null");
		if (!Boolean.valueOf(on).equals(choices.put(playerId, on))) setDirty();
	}
}
