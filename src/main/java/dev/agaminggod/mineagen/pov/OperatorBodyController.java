package dev.agaminggod.mineagen.pov;

import net.minecraft.server.level.ServerPlayer;

/** Drives one agent's body from one takeover session's input, on the server thread only. */
public interface OperatorBodyController {
	/** Takes the operator input lease so model input loses arbitration; {@link #active()} says whether it was won. */
	void begin(ServerPlayer operator);

	/** Applied on the next server tick; a newer frame replaces an older one. */
	void applyFrame(OperatorInputPayload frame);

	void applyAction(ServerPlayer operator, OperatorActionPayload action);

	default void applyText(OperatorTextPayload text) {
	}

	/** A creative slot change, or a drop with slot -1. */
	default void applyCreativeSlot(OperatorCreativeSlotPayload slot) {
	}

	/** Every server tick while active; re-acquires leases that lifecycle events cleared. */
	void tick();

	/** Leaves the body neutral; safe to call more than once. */
	void end();

	boolean active();

	/** 0 before any frame; echoed in poses for latency checks. */
	default int lastInputSequence() {
		return 0;
	}
}
