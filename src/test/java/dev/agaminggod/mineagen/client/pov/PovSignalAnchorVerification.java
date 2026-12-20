package dev.agaminggod.mineagen.client.pov;

import java.lang.reflect.Field;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.flag.FeatureFlags;

/**
 * The spectate camera's signal-loss marker on a real client level (which assigns no entity IDs since 26.2): losing
 * the agent, holding the view, the agent coming back, a level change and leaving the view.
 */
public final class PovSignalAnchorVerification {
	private static int checks;

	private PovSignalAnchorVerification() {
	}

	public static int verify() {
		checks = 0;
		net.minecraft.server.Bootstrap.bootStrap();
		sun.misc.Unsafe unsafe = unsafe();
		ClientLevel level = clientLevel(unsafe);
		PovSignalAnchor anchor = new PovSignalAnchor();
		check(anchor.current() == null, "no marker exists before the signal is lost");

		Entity lost = anchor.hold(level, 12.5D, 71.62D, -3.5D, 90.0F, 15.0F);
		check(lost instanceof Marker, "losing the agent puts the camera on a marker");
		check(entityId(lost) == PovSignalAnchor.ENTITY_ID, "the marker has a fixed ID that mods can read without a crash");
		check(PovSignalAnchor.ENTITY_ID < 0, "the marker ID can never match a server entity's");
		check(lost.getX() == 12.5D && lost.getY() == 71.62D && lost.getZ() == -3.5D, "the marker holds the agent's last eye position");
		check(lost.getYRot() == 90.0F && lost.getXRot() == 15.0F, "the marker keeps the view's direction");
		check(lost.level() == level && !lost.isRemoved(), "the marker belongs to the watcher's level");
		check(anchor.hold(level, 0.0D, 0.0D, 0.0D, 0.0F, 0.0F) == lost, "the view holds the same marker while the signal stays lost");

		anchor.discard();
		check(lost.isRemoved() && anchor.current() == null, "the agent coming back drops the marker");
		Entity lostAgain = anchor.hold(level, 1.0D, 64.0D, 1.0D, 0.0F, 0.0F);
		check(lostAgain != lost && entityId(lostAgain) == PovSignalAnchor.ENTITY_ID, "a second loss makes a fresh marker with the same ID");

		ClientLevel nextLevel = clientLevel(unsafe);
		Entity moved = anchor.hold(nextLevel, 1.0D, 64.0D, 1.0D, 0.0F, 0.0F);
		check(moved != lostAgain && lostAgain.isRemoved() && moved.level() == nextLevel, "a new level replaces the old level's marker");
		check(entityId(moved) == PovSignalAnchor.ENTITY_ID, "the replacement marker also has the fixed ID");

		anchor.discard();
		check(moved.isRemoved() && anchor.current() == null, "leaving the view drops the marker");
		anchor.discard();
		check(anchor.current() == null, "leaving twice is harmless");
		return checks;
	}

	private static int entityId(Entity entity) {
		try {
			return entity.getId();
		} catch (IllegalStateException unassigned) {
			throw new AssertionError("the signal-loss marker has no entity ID: " + unassigned.getMessage(), unassigned);
		}
	}

	// A client level as the watcher's game holds it, minus a world: entity creation only reads its enabled features.
	private static ClientLevel clientLevel(sun.misc.Unsafe unsafe) {
		try {
			ClientPacketListener connection = (ClientPacketListener) unsafe.allocateInstance(ClientPacketListener.class);
			set(unsafe, connection, ClientPacketListener.class, "enabledFeatures", FeatureFlags.VANILLA_SET);
			ClientLevel level = (ClientLevel) unsafe.allocateInstance(ClientLevel.class);
			set(unsafe, level, ClientLevel.class, "connection", connection);
			return level;
		} catch (ReflectiveOperationException error) {
			throw new AssertionError("could not build a client level fixture", error);
		}
	}

	private static void set(sun.misc.Unsafe unsafe, Object target, Class<?> owner, String name, Object value) throws ReflectiveOperationException {
		unsafe.putObject(target, unsafe.objectFieldOffset(owner.getDeclaredField(name)), value);
	}

	private static sun.misc.Unsafe unsafe() {
		try {
			Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
			field.setAccessible(true);
			return (sun.misc.Unsafe) field.get(null);
		} catch (ReflectiveOperationException error) {
			throw new AssertionError(error);
		}
	}

	private static void check(boolean condition, String label) {
		if (!condition) throw new AssertionError(label);
		checks++;
	}
}
