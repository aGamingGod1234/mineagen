package dev.agaminggod.mineagen.client.render;

import com.mojang.authlib.GameProfile;
import dev.agaminggod.mineagen.agent.AgentIdentity;
import dev.agaminggod.mineagen.agent.AgentVisualIdentity;
import dev.agaminggod.mineagen.client.control.AgentClientRoster;
import dev.agaminggod.mineagen.control.AgentControlAgent;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.ClientAsset;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.player.PlayerModelType;
import net.minecraft.world.entity.player.PlayerSkin;

public final class AgentPlayerSkins {
	private static final int MAX_CACHED_NAMES = 256;
	private static final ConcurrentHashMap<String, UUID> OFFLINE_UUIDS = new ConcurrentHashMap<>(32);
	private static final ConcurrentHashMap<Identifier, Optional<PlayerSkin>> SKINS_BY_TEXTURE = new ConcurrentHashMap<>(32);
	private static final ConcurrentHashMap<String, Optional<AgentIdentity.SkinIdentity>> LEGACY_SKINS = new ConcurrentHashMap<>(32);

	private AgentPlayerSkins() {
	}

	private static UUID offlineUuid(String name) {
		UUID cached = OFFLINE_UUIDS.get(name);
		if (cached != null) return cached;
		UUID computed = AgentIdentity.offlinePlayerUuid(name);
		if (OFFLINE_UUIDS.size() >= MAX_CACHED_NAMES) OFFLINE_UUIDS.clear();
		OFFLINE_UUIDS.put(name, computed);
		return computed;
	}

	private static Optional<PlayerSkin> skinForTexture(Identifier texture) {
		Optional<PlayerSkin> cached = SKINS_BY_TEXTURE.get(texture);
		if (cached != null) return cached;
		ClientAsset.Texture body = new ClientAsset.ResourceTexture(texture, texture);
		Optional<PlayerSkin> created = Optional.of(new PlayerSkin(body, null, null, PlayerModelType.WIDE, false));
		SKINS_BY_TEXTURE.putIfAbsent(texture, created);
		return created;
	}

	public static Optional<PlayerSkin> forProfile(GameProfile profile) {
		String name = profile.name();
		AgentControlAgent agent = AgentClientRoster.agentForPlayer(name).orElse(null);
		AgentVisualIdentity.Resolved identity;
		if (agent != null) {
			if (!profile.id().equals(offlineUuid(agent.playerName()))) return Optional.empty();
			identity = AgentVisualIdentity.resolve(agent.provider(), agent.model(), agent.skinVariant());
		} else {
			// Old transport names can identify a body before its first roster arrives.
			Optional<AgentIdentity.SkinIdentity> legacyOpt = LEGACY_SKINS.get(name);
			if (legacyOpt == null) {
				legacyOpt = AgentIdentity.skinForPlayerName(name);
				if (LEGACY_SKINS.size() >= MAX_CACHED_NAMES) LEGACY_SKINS.clear();
				LEGACY_SKINS.put(name, legacyOpt);
			}
			AgentIdentity.SkinIdentity legacy = legacyOpt.orElse(null);
			if (legacy == null || !profile.id().equals(offlineUuid(name))) return Optional.empty();
			identity = legacy.modelFamily().isBlank()
					? AgentVisualIdentity.resolveProviderFallback(legacy.provider(), legacy.variant())
					: AgentVisualIdentity.resolveFamily(legacy.provider(), legacy.modelFamily(), legacy.variant());
		}
		return skinForTexture(textureFor(identity));
	}

	public static Identifier textureFor(AgentVisualIdentity.Resolved identity) {
		return Identifier.parse(AgentVisualIdentity.renderTexturePath(identity));
	}
}
