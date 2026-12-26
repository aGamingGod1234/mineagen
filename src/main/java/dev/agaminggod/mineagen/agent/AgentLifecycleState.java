package dev.agaminggod.mineagen.agent;

public enum AgentLifecycleState {
	IDLE,
	STARTING,
	PLANNING,
	ACTING,
	PAUSED,
	COMPLETED,
	ERROR,
	DEAD,
	DISCONNECTED;

	public boolean isActive() {
		return this == STARTING || this == PLANNING || this == ACTING;
	}

	/** No task is running and none is about to; the coordinator's PARKED_NATIVE_STATES are the same four. */
	public boolean isParked() {
		return this == IDLE || this == PAUSED || this == COMPLETED || this == ERROR;
	}

	public boolean isReloadUncertain() {
		return isActive() || this == DISCONNECTED;
	}
}
