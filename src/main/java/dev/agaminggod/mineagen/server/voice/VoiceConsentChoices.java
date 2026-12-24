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

/**
 * Each player's own answer, on this world, to "may the agents hear my microphone". No entry means never asked: off. A yes is
 * saved as the receiver it was given for, so it does not count for another one.
 */
public final class VoiceConsentChoices extends SavedData {
	static final Codec<VoiceConsentChoices> CODEC = Codec.unboundedMap(UUIDUtil.STRING_CODEC, Codec.STRING)
			.xmap(VoiceConsentChoices::new, data -> Map.copyOf(data.choices));
	private static final SavedDataType<VoiceConsentChoices> TYPE = new SavedDataType<>(
			Identifier.fromNamespaceAndPath("mineagen", "voice_consent"), VoiceConsentChoices::new,
			CODEC, DataFixTypes.SAVED_DATA_COMMAND_STORAGE);

	private static final String OFF = "OFF";

	private final Map<UUID, String> choices = new HashMap<>();

	public VoiceConsentChoices() { }

	private VoiceConsentChoices(Map<UUID, String> saved) { choices.putAll(saved); }

	public static VoiceConsentChoices get(MinecraftServer server) {
		return server.overworld().getDataStorage().computeIfAbsent(TYPE);
	}

	/** Empty when this player never chose, or said yes to another receiver than {@code receiver}. */
	public Optional<Boolean> of(UUID playerId, SpeechReceiver receiver) {
		String saved = choices.get(playerId);
		if (OFF.equals(saved)) return Optional.of(false);
		return receiver.name().equals(saved) ? Optional.of(true) : Optional.empty();
	}

	/** Applies the answer now and starts saving it, without waiting for the next autosave. */
	public static void choose(MinecraftServer server, UUID playerId, boolean on, SpeechReceiver receiver) {
		get(server).set(playerId, on, receiver);
		VoiceConsentRegistry.apply(server, playerId, Optional.of(on));
		server.overworld().getDataStorage().scheduleSave();
	}

	/** Back to never asked. */
	public void forget(UUID playerId) {
		if (choices.remove(playerId) != null) setDirty();
	}

	void set(UUID playerId, boolean on, SpeechReceiver receiver) {
		Objects.requireNonNull(playerId, "playerId must not be null");
		String answer = on ? receiver.name() : OFF;
		if (!answer.equals(choices.put(playerId, answer))) setDirty();
	}
}
