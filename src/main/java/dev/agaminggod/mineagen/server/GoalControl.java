package dev.agaminggod.mineagen.server;

import dev.agaminggod.mineagen.compat.McCommands;
import java.util.Objects;
import java.util.function.Predicate;
import net.minecraft.commands.CommandSourceStack;

public final class GoalControl {
	/** For a command's {@code requires}: from 26.4 the game takes only its own permission check there, never a lambda. */
	public static final Predicate<CommandSourceStack> MAY_CONTROL = McCommands.gameMasters();

	private GoalControl() {
	}

	public static boolean mayControl(CommandSourceStack source) {
		Objects.requireNonNull(source, "source must not be null");
		return MAY_CONTROL.test(source);
	}
}
