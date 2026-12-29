package dev.agaminggod.mineagen.client.render;

import com.mojang.authlib.GameProfile;
import dev.agaminggod.mineagen.agent.AgentVisualIdentity;
import dev.agaminggod.mineagen.client.control.AgentClientRoster;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.ClientAsset;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.player.PlayerModelType;
import net.minecraft.world.entity.player.PlayerSkin;

public final class AgentPlayerSkins {
	private static final ConcurrentHashMap<String, Optional<PlayerSkin>> SKINS_BY_TEXTURE = new ConcurrentHashMap<>(32);

	private AgentPlayerSkins() {
	}

	public static Optional<PlayerSkin> forProfile(GameProfile profile) {
		AgentClientRoster.Body body = AgentClientRoster.body(profile.name());
		if (!body.is(profile.id()) || body.look() == null) return Optional.empty();
		String texture = AgentVisualIdentity.renderTexturePath(body.look());
		Optional<PlayerSkin> skin = SKINS_BY_TEXTURE.get(texture);
		return skin != null ? skin : SKINS_BY_TEXTURE.computeIfAbsent(texture, path -> {
			Identifier id = Identifier.parse(path);
			return Optional.of(new PlayerSkin(new ClientAsset.ResourceTexture(id, id), null, null, PlayerModelType.WIDE, false));
		});
	}

	public static Identifier textureFor(AgentVisualIdentity.Resolved identity) {
		return Identifier.parse(AgentVisualIdentity.renderTexturePath(identity));
	}
}
