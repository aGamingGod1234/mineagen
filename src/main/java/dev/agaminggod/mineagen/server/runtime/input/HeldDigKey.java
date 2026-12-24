package dev.agaminggod.mineagen.server.runtime.input;

import carpet.script.utils.Tracer;
import dev.agaminggod.mineagen.server.Switches;
import dev.agaminggod.mineagen.server.pov.AgentControlReservations;
import java.util.function.BooleanSupplier;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;
import net.minecraft.world.phys.HitResult;

/**
 * The 5-tick pause after a broken block, for a player who keeps the attack key held. A client counts it down on every tick
 * the held key points at any block, also while the view turns to the next one and while the body steps on. Controllers
 * press attack only with the crosshair on the block they want, so Carpet ran the pause after the turn or the step
 * instead of during it. It never shortens the pause and never starts on a block: from 0 the controller's own press digs.
 */
public final class HeldDigKey {
	private boolean held;
	private int last, slot = -1;
	private Item inSlot;

	/**
	 * One tick after Carpet's own actions ran.
	 *
	 * @param pressed  the attack key is pressed, so Carpet counted the pause itself this tick
	 * @param free     nothing makes a player let go of the key: no item in use, no open screen, no spear, no one else at
	 *                 the controls
	 * @param onBlock  the crosshair is on a block in reach
	 * @return the pause left
	 */
	int tick(int pause, boolean pressed, boolean free, BooleanSupplier onBlock) {
		if (pause <= 0 || !free) held = false;
		// A pressed key that neither broke a block nor counted down was on a mob or in the air: that press is a new one.
		else if (pressed) held = pause != last;
		else if (held && onBlock.getAsBoolean()) pause--;
		last = pause;
		return pause;
	}

	public int tick(ServerPlayer player, int pause, boolean pressed) {
		if (pause <= 0) {
			slot = -1;
			return tick(pause, pressed, false, () -> false);
		}
		if (!enabled()) return pause;
		boolean free = sameHand(player.getInventory().getSelectedSlot(), player.getMainHandItem().getItem())
				&& !player.getMainHandItem().has(DataComponents.PIERCING_WEAPON) && !player.isUsingItem() && !player.isSpectator() && player.isAlive() && player.containerMenu == player.inventoryMenu
				&& AgentInputRuntime.findAgentId(player)
						.map(agentId -> !AgentControlReservations.isReserved(player.level().getServer(), agentId)).orElse(false);
		return tick(pause, pressed, free, () -> Tracer.rayTrace(player, 1.0F, player.blockInteractionRange(), false).getType() == HitResult.Type.BLOCK);
	}

	/** This tick's press broke a block at the first touch, which leaves the pause as it was. */
	public void hitBlock() {
		last = -1;
	}

	/** False when another item came into the slot in hand: a player opens the inventory for that. Another slot is a key press. */
	boolean sameHand(int slot, Item item) {
		boolean same = slot != this.slot || item == inSlot;
		this.slot = slot;
		inSlot = item;
		return same;
	}

	/** Off unless -Dmineagen.body.fasterHands=true. */
	static boolean enabled() {
		return Switches.get("body.fasterHands");
	}
}
