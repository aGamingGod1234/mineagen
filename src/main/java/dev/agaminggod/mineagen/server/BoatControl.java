package dev.agaminggod.mineagen.server;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/** Applies a {@link dev.agaminggod.mineagen.control.BoatControlPayload} for the local host. Runs on the server thread. */
final class BoatControl {
	private BoatControl() { }

	static void handle(MinecraftServer server, ServerPlayer player, String action, boolean allowed) {
		if (!allowed) {
			refuse(player, "Only the player hosting this world can change this, and cheats have to be on.");
			return;
		}
		Path root = ProviderApiKeyStore.runtimeRoot();
		try {
			BoatAccount.Settings settings = BoatAccount.settings(root);
			switch (action) {
				case "runs_on:boat" -> {
					BoatAccount.saveSettings(root, new BoatAccount.Settings(true, settings.signInConsent()));
					AgentServerRuntime.reloadProviderCredentials(server);
					say(player, "Agents now run on a boat machine. Starting it...");
				}
				case "runs_on:local", "stop_machine" -> {
					BoatAccount.saveSettings(root, new BoatAccount.Settings(false, settings.signInConsent()));
					AgentServerRuntime.reloadProviderCredentials(server);
					say(player, "Agents now run on this PC. The boat machine is being stopped and deleted.");
				}
				case "consent:on", "consent:off" -> {
					BoatAccount.saveSettings(root, new BoatAccount.Settings(settings.runsOnBoat(), action.endsWith("on")));
					if (settings.runsOnBoat()) AgentServerRuntime.reloadProviderCredentials(server);
				}
				case "sign_in:boat" -> {
					CompletableFuture<Void> signIn = BoatAccount.oauthAvailable()
							? BoatAccount.signIn(root, BoatControl::openBrowser)
							: BoatAccount.BoatCli.login();
					say(player, "Opening boat sign-in in your browser...");
					signIn.whenComplete((ignored, failure) -> server.execute(() -> {
						if (failure == null) say(player, "Signed in to boat.");
						else refuse(player, "You're not signed in to boat yet. Press Sign in with boat to try again.");
						if (failure == null && BoatAccount.settings(root).runsOnBoat()) AgentServerRuntime.reloadProviderCredentials(server);
					}));
				}
				case "sign_out:boat" -> {
					if (settings.runsOnBoat()) {
						BoatAccount.saveSettings(root, new BoatAccount.Settings(false, settings.signInConsent()));
						AgentServerRuntime.reloadProviderCredentials(server);
					}
					say(player, "Signing out of boat...");
					// Off the server thread (a network call); the runner deletes its machine first, as it needs the token.
					CompletableFuture.runAsync(() -> {
						long deadline = System.currentTimeMillis() + 90_000L;
						while (BoatAccount.machineActive(root) && System.currentTimeMillis() < deadline) {
							try { Thread.sleep(500L); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return; }
						}
						BoatAccount.signOut(root);
					}).whenComplete((ignored, failure) -> server.execute(() -> {
						if (failure == null) say(player, "Signed out of boat.");
						else refuse(player, "You're still signed in to boat. Try signing out again.");
						AgentControlSync.requestSnapshot(player);
					}));
				}
				case "sign_in:codex", "sign_in:claude" -> {
					String provider = action.substring("sign_in:".length());
					String tool = provider.equals("codex") ? "Codex" : "Claude";
					String command = String.join(" ", loginCommand(provider));
					say(player, "Your browser should open now to sign in to " + tool + ". If nothing opens, open a terminal, type " + command
							+ ", then press Rescan under New agent.");
					long started = System.nanoTime();
					providerLogin(provider).whenComplete((ignored, failure) -> server.execute(() -> {
						if (failure == null) say(player, "Signed in to " + tool + ". It's ready to use in a moment.");
						else refuse(player, notSignedIn(tool, command, TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started)));
						// On boat the machine holds the sign-in copied at start, so a new sign-in needs a coordinator restart.
						if (failure == null && BoatAccount.settings(root).runsOnBoat()) AgentServerRuntime.reloadProviderCredentials(server);
						else AgentServerRuntime.requestProviderRescan(server);
					}));
				}
				default -> throw new IllegalArgumentException("Unknown boat action");
			}
		} catch (IOException | RuntimeException failure) {
			refuse(player, "That couldn't be saved. Check that Minecraft can write to its own folder.");
		}
		AgentControlSync.requestSnapshot(player);
	}

	/** The player's default browser. Minecraft's own opener is client-only in 26.x, and this runs on the host's server. */
	private static void openBrowser(URI uri) {
		String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
		List<String> command = os.startsWith("windows") ? List.of("rundll32", "url.dll,FileProtocolHandler", uri.toString())
				: os.contains("mac") ? List.of("open", uri.toString()) : List.of("xdg-open", uri.toString());
		try { new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start(); }
		catch (IOException failure) { throw new IllegalStateException("could not open the browser"); }
	}

	/** No one closes a browser page within a few seconds, so a sign-in that ends sooner never opened one. */
	static String notSignedIn(String tool, String command, long seconds) {
		return seconds < 4 ? tool + "'s sign-in didn't start. Open a terminal, type " + command + ", then press Rescan under New agent."
				: "You're not signed in to " + tool + " yet. Press Sign in with " + tool + " to try again.";
	}

	private static List<String> loginCommand(String provider) {
		return provider.equals("codex") ? List.of("codex", "login") : List.of("claude", "auth", "login");
	}

	/** Runs the provider's own sign-in command (it opens the browser), then the caller rescans. */
	static CompletableFuture<Void> providerLogin(String provider) {
		List<String> login = loginCommand(provider);
		boolean windows = System.getProperty("os.name", "").startsWith("Windows");
		List<String> command = windows ? java.util.stream.Stream.concat(java.util.stream.Stream.of("cmd.exe", "/c"), login.stream()).toList() : login;
		return CompletableFuture.runAsync(() -> {
			try {
				Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
				if (!process.waitFor(5, TimeUnit.MINUTES) || process.exitValue() != 0) {
					process.destroyForcibly();
					throw new IllegalStateException("sign-in did not finish");
				}
			} catch (IOException failure) { throw new IllegalStateException("sign-in could not start"); }
			catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException("interrupted"); }
		});
	}

	private static void say(ServerPlayer player, String message) {
		answer(player, true, message);
	}

	private static void refuse(ServerPlayer player, String message) {
		answer(player, false, message);
	}

	private static void answer(ServerPlayer player, boolean done, String message) {
		player.sendSystemMessage(Component.literal(message));
		AgentControlSync.storeResult(player.getUUID(), done, message);
	}
}
