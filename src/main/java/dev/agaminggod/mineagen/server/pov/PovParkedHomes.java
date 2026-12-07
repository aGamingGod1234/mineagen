package dev.agaminggod.mineagen.server.pov;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;
import net.minecraft.world.phys.Vec3;

/**
 * Where each spectator's body stood before it followed an agent out of its level, for as long as it waits away. A clean
 * exit takes the body home and clears the entry before the player is saved; the entry only outlives a session when the
 * server crashed while the body waited above the agent, and the next login uses it to bring the body home.
 * It is written in the same save pass as the player files, so after a crash the two describe the same moment.
 */
public final class PovParkedHomes extends SavedData {
	static final int MAX_ENTRIES = 1024;
	private static final Codec<UUID> UUID_CODEC = Codec.STRING.xmap(UUID::fromString, UUID::toString);
	static final Codec<Parked> PARKED_CODEC = RecordCodecBuilder.create(instance -> instance.group(
			UUID_CODEC.fieldOf("player").forGetter(Parked::player),
			Codec.string(1, 256).fieldOf("dimension").forGetter(Parked::homeDimension),
			Codec.DOUBLE.fieldOf("x").forGetter(parked -> parked.home().position().x),
			Codec.DOUBLE.fieldOf("y").forGetter(parked -> parked.home().position().y),
			Codec.DOUBLE.fieldOf("z").forGetter(parked -> parked.home().position().z),
			Codec.FLOAT.fieldOf("yaw").forGetter(parked -> parked.home().yaw()),
			Codec.FLOAT.fieldOf("pitch").forGetter(parked -> parked.home().pitch()),
			Codec.BOOL.fieldOf("invulnerable").forGetter(parked -> parked.home().invulnerable()),
			Codec.BOOL.fieldOf("mayfly").forGetter(parked -> parked.home().mayfly()),
			Codec.BOOL.fieldOf("flying").forGetter(parked -> parked.home().flying())
	).apply(instance, (player, dimension, x, y, z, yaw, pitch, invulnerable, mayfly, flying) -> new Parked(player, dimension,
			new PovSession.Home(new Vec3(x, y, z), yaw, pitch, invulnerable, mayfly, flying))));
	private static final Codec<PovParkedHomes> CODEC = PARKED_CODEC.listOf(0, MAX_ENTRIES)
			.optionalFieldOf("parked", List.of()).codec().xmap(PovParkedHomes::new, PovParkedHomes::entries);
	public static final SavedDataType<PovParkedHomes> TYPE = new SavedDataType<>(
			Identifier.fromNamespaceAndPath("mineagen", "pov_parked_homes"), PovParkedHomes::new,
			CODEC, DataFixTypes.SAVED_DATA_COMMAND_STORAGE);

	/** A body waiting away from home: its player, its home level's id and where and how it stood there. */
	record Parked(UUID player, String homeDimension, PovSession.Home home) {
		Parked {
			Objects.requireNonNull(player, "player must not be null");
			Objects.requireNonNull(homeDimension, "homeDimension must not be null");
			Objects.requireNonNull(home, "home must not be null");
		}

		Optional<ResourceKey<Level>> homeLevel() {
			Identifier id = Identifier.tryParse(homeDimension);
			return id == null ? Optional.empty() : Optional.of(ResourceKey.create(Registries.DIMENSION, id));
		}
	}

	private final Map<UUID, Parked> parked = new LinkedHashMap<>();

	public PovParkedHomes() { }

	private PovParkedHomes(List<Parked> entries) {
		for (Parked entry : entries) parked.put(entry.player(), entry);
	}

	public static PovParkedHomes get(MinecraftServer server) {
		return server.overworld().getDataStorage().computeIfAbsent(TYPE);
	}

	List<Parked> entries() { return List.copyOf(parked.values()); }

	/** The first departure wins: later hops and re-centres of a body already away never overwrite its home. */
	void park(Parked entry) {
		Objects.requireNonNull(entry, "entry must not be null");
		if (parked.size() >= MAX_ENTRIES && !parked.containsKey(entry.player())) return;
		if (parked.putIfAbsent(entry.player(), entry) == null) setDirty();
	}

	Optional<Parked> get(UUID player) { return Optional.ofNullable(parked.get(player)); }

	boolean contains(UUID player) { return parked.containsKey(player); }

	void clear(UUID player) {
		if (parked.remove(player) != null) setDirty();
	}
}
