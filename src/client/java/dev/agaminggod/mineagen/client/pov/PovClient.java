package dev.agaminggod.mineagen.client.pov;

import dev.agaminggod.mineagen.client.compat.McClientCompat;

import com.mojang.blaze3d.platform.InputConstants;
import dev.agaminggod.mineagen.agent.AgentIdentity;
import dev.agaminggod.mineagen.client.control.AgentControlClient;
import dev.agaminggod.mineagen.client.mixin.CameraEyeHeightAccessor;
import dev.agaminggod.mineagen.client.pov.screen.PovScreens;
import dev.agaminggod.mineagen.control.AgentControlCommandBuilder;
import dev.agaminggod.mineagen.pov.AgentPovMenuPayload;
import dev.agaminggod.mineagen.pov.AgentPovPosePayload;
import dev.agaminggod.mineagen.pov.AgentPovStatePayload;
import dev.agaminggod.mineagen.pov.PovDeath;
import dev.agaminggod.mineagen.pov.PovIdentity;
import dev.agaminggod.mineagen.pov.PovStopPayload;
import dev.agaminggod.mineagen.pov.PovVitals;
import java.util.Optional;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLevelEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.CameraType;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.player.Player;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Client side of /mineagen spectate and /mineagen takeover: session state, camera binding, hand source and the exit key. */
public final class PovClient {
	private static final Logger LOGGER = LoggerFactory.getLogger(PovClient.class);
	// Category is a record, so an equal id joins AgentControlClient's registered "Mineagen" group. Unbound, the only way
	// out was the chat command, and a mirrored agent screen kept chat from opening (playtest). F9 is free in vanilla (F4,
	// F6 and F7-F8 are its debug keys or common mods'). The id is new: options.txt keeps every binding, so the old
	// unbound "exit_agent_view" would have stayed unbound on every install that ever ran the mod.
	private static final KeyMapping EXIT_VIEW = new KeyMapping(
			"key.mineagen.leave_agent_view",
			McClientCompat.KEYBOARD,
			InputConstants.KEY_F9,
			new KeyMapping.Category(Identifier.fromNamespaceAndPath("mineagen", "controls"))
	);
	// Poses arrive every server tick; this long without any payload means the server stopped streaming.
	private static final int SILENT_SERVER_TICKS = 40;
	private static final PovSessionTracker TRACKER = new PovSessionTracker();
	private static final PovBodyMonitor BODY = new PovBodyMonitor();
	private static final PovHands HANDS = new PovHands();
	private static final PovBodyPosition BODY_POSITION = new PovBodyPosition();
	private static final PovLatencyProbe LATENCY = new PovLatencyProbe(LOGGER::info);
	// A teleport or respawn this far is shown as a cut rather than a one-tick streak across the world.
	private static final double SNAP_DISTANCE_SQR = 8.0D * 8.0D;
	// The corner label: a dark backdrop at about half opacity behind light text, clear of the action bar and hotbar.
	private static final int LABEL_MARGIN = 4;
	private static final int LABEL_PADDING = 2;
	private static final int LABEL_BACKDROP = 0x80000000;
	private static final int LABEL_TEXT = 0xFFE0E0E0;
	private static Entity followedBody;
	private static PovBodyPosition.Position lastFollowed;
	private static boolean registered;
	private static AgentPovStatePayload latestState;
	private static AgentPovMenuPayload latestMenu;
	private static float attackStrength = 1.0F;
	private static int poseFlags;
	private static int silentTicks;
	private static ClientLevel sessionLevel;
	private static boolean cameraCaptured;
	private static Entity previousCamera;
	private static CameraType previousCameraType;
	private static final PovSignalAnchor SIGNAL_ANCHOR = new PovSignalAnchor();
	private static boolean hasLastPosition;
	private static double lastX;
	private static double lastEyeY;
	private static double lastZ;

	private PovClient() {
	}

	public static synchronized void register() {
		if (registered) return;
		KeyMappingHelper.registerKeyMapping(EXIT_VIEW);
		if (!ClientPlayNetworking.registerGlobalReceiver(AgentPovStatePayload.TYPE,
				(payload, context) -> context.client().execute(() -> acceptState(context.client(), payload))))
			throw new IllegalStateException("Agent POV state receiver is already registered");
		if (!ClientPlayNetworking.registerGlobalReceiver(AgentPovPosePayload.TYPE,
				(payload, context) -> context.client().execute(() -> acceptPose(payload))))
			throw new IllegalStateException("Agent POV pose receiver is already registered");
		if (!ClientPlayNetworking.registerGlobalReceiver(AgentPovMenuPayload.TYPE,
				(payload, context) -> context.client().execute(() -> acceptMenu(payload))))
			throw new IllegalStateException("Agent POV menu receiver is already registered");
		if (!ClientPlayNetworking.registerGlobalReceiver(PovStopPayload.TYPE,
				(payload, context) -> context.client().execute(() -> acceptStop(context.client(), payload))))
			throw new IllegalStateException("Agent POV stop receiver is already registered");
		if (!ClientPlayNetworking.registerGlobalReceiver(dev.agaminggod.mineagen.pov.AgentPovBookPayload.TYPE,
				(payload, context) -> context.client().execute(() -> PovScreens.openBook(TRACKER.session().orElse(null), payload))))
			throw new IllegalStateException("Agent POV book receiver is already registered");
		ClientTickEvents.END_CLIENT_TICK.register(PovClient::tick);
		ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> client.execute(() -> {
			endLocal(client);
			TRACKER.resetConnection();
		}));
		ClientLevelEvents.AFTER_CLIENT_LEVEL_CHANGE.register((client, level) -> {
			if (TRACKER.session().isPresent() && sessionLevel != null && level != sessionLevel && !followLevel(client)) endLocal(client);
		});
		registered = true;
	}

	public static Optional<PovClientSession> session() {
		return TRACKER.session();
	}

	public static boolean isTakeover() {
		return TRACKER.session().map(PovClientSession::takeover).orElse(false);
	}

	public static boolean signalLost() {
		return TRACKER.phase() == PovSessionTracker.Phase.SIGNAL_LOST;
	}

	/** Asks the server to end the view; permission checks and the actual exit stay server-side. */
	public static void requestExit() {
		Minecraft client = Minecraft.getInstance();
		PovClientSession current = TRACKER.session().orElse(null);
		if (current == null) return;
		if (client.getConnection() != null) client.getConnection().sendCommand(
				AgentControlCommandBuilder.ROOT + (current.takeover() ? " takeover exit" : " spectate exit"));
		// With the stream already silent no stop payload will come, so the exit is local only.
		if (client.getConnection() == null || silentTicks >= SILENT_SERVER_TICKS) endLocal(client);
	}

	/** The exit key, pressed inside a screen (key mappings are only polled with no screen open). */
	public static boolean isExitKey(net.minecraft.client.input.KeyEvent event) {
		return EXIT_VIEW.matches(event);
	}

	/** The exit key's current binding, as the controls screen names it. */
	public static Component exitKeyName() {
		return EXIT_VIEW.getTranslatedKeyMessage();
	}

	public static Optional<PovVitals> vitals() {
		return Optional.ofNullable(latestState).map(AgentPovStatePayload::vitals);
	}

	public static Optional<PovDeath> death() {
		return Optional.ofNullable(latestState).flatMap(AgentPovStatePayload::death);
	}

	public static Optional<AgentPovStatePayload> latestState() {
		return Optional.ofNullable(latestState);
	}

	public static Optional<AgentPovMenuPayload> latestMenu() {
		return Optional.ofNullable(latestMenu);
	}

	/** The last server look reset that {@link PovLook} has adopted; echo it with takeover input. */
	public static int lookResetSeq() {
		return TRACKER.lookResetSeq();
	}

	public static float attackStrength() {
		return attackStrength;
	}

	public static int poseFlags() {
		return poseFlags;
	}

	public static boolean isActive() {
		return TRACKER.session().isPresent();
	}

	/**
	 * True when {@code entity} is the operator's own body seen from an agent view: the body stays in the world
	 * during spectate and takeover, so it is drawn like any other player. A spectator body stays hidden, as it is
	 * for everyone else.
	 */
	/** True while the taken-over agent is asleep, which is when vanilla would show the in-bed screen. */
	public static boolean agentSleeping() {
		if (!isTakeover()) return false;
		AbstractClientPlayer agent = agentPlayer();
		return agent != null && agent.isSleeping();
	}

	public static boolean showsOperatorBody(Object entity) {
		if (!isActive()) return false;
		Minecraft client = Minecraft.getInstance();
		return entity != null && entity == client.player && client.getCameraEntity() != client.player
				&& !client.player.isSpectator();
	}

	/**
	 * The agent's in-level client entity while it is what the camera shows. Null without a session,
	 * while the signal is lost or while the agent is dead, so first-person hands draw nothing then.
	 */
	public static AbstractClientPlayer agentPlayer() {
		if (TRACKER.phase() != PovSessionTracker.Phase.ACTIVE) return null;
		if (latestState != null && latestState.death().isPresent()) return null;
		Minecraft client = Minecraft.getInstance();
		return client.getCameraEntity() instanceof AbstractClientPlayer player && player != client.player
				&& PovView.isTarget(player) && !player.isRemoved() && !player.isDeadOrDying()
				? player : null;
	}

	/**
	 * Binds that happen outside the tick loop (state payload, respawn) can be followed by frames before
	 * the next client tick; seeding the bob there keeps the hands level with the agent's look at once.
	 */
	private static void seedHands(Player agent) {
		if (agent != null && !HANDS.seeded()) HANDS.tick(agent.getViewXRot(1.0F), agent.getViewYRot(1.0F));
	}

	/**
	 * Spectate free look is wanted while the operator holds the bound sneak key with no screen open. Takeover never
	 * free-looks: there the mouse drives the body. Called every frame from the mouse hook and every tick here, so a
	 * press or release lands on the next frame and a release while the mouse is not captured still returns.
	 */
	public static void updateFreeLook(Minecraft client) {
		PovClientSession current = TRACKER.session().orElse(null);
		boolean wanted = current != null && !current.takeover() && McClientCompat.screen(client) == null && client.options.keyShift.isDown();
		PovFreeLook.hold(wanted, System.nanoTime());
	}

	/**
	 * While the camera is off the agent's look the agent's hands are hidden: drawn at the camera they would claim the
	 * agent looks where the operator does. They come back once the return ease has landed on the agent's look.
	 */
	public static boolean handsHidden() {
		return PovFreeLook.detached(System.nanoTime());
	}

	/** Smoothed agent look for the first-person hands; advanced once per client tick. */
	public static PovHands hands() {
		return HANDS;
	}

	/** Called after vanilla rebuilt the local player; keeps the view in the same level or a spectate view's new one. */
	public static void afterRespawn(Minecraft client) {
		PovClientSession current = TRACKER.session().orElse(null);
		if (current == null) return;
		if (client.level == null || client.player == null
				|| (sessionLevel != null && client.level != sessionLevel && !followLevel(client))) {
			endLocal(client);
			return;
		}
		// Vanilla pointed the camera at the new local player; that is now what exit restores.
		if (cameraCaptured) previousCamera = client.player;
		seedHands(bindCamera(client, current));
	}

	private static void acceptState(Minecraft client, AgentPovStatePayload payload) {
		PovIdentity identity = payload.identity();
		PovClientSession next = new PovClientSession(identity.sessionId(), identity.mode(), identity.agentUuid(), identity.agentName());
		PovSessionTracker.StateResult result = TRACKER.acceptState(next, identity.revision(), identity.lookResetSeq());
		if (result == PovSessionTracker.StateResult.STALE) return;
		silentTicks = 0;
		if (result == PovSessionTracker.StateResult.SWITCHED) PovScreens.closeAll();
		if (result != PovSessionTracker.StateResult.UPDATED) begin(client, next);
		latestState = payload;
		PovHudProxy.update(client, next, payload);
		PovScreens.onState(next, payload);
		if (result != PovSessionTracker.StateResult.UPDATED && client.level != null && client.player != null) {
			seedHands(bindCamera(client, next));
		}
	}

	private static void acceptPose(AgentPovPosePayload payload) {
		PovSessionTracker.PoseResult result = TRACKER.acceptPose(payload.sessionId());
		if (result == PovSessionTracker.PoseResult.IGNORED) return;
		silentTicks = 0;
		PovView.acceptPose(payload.yaw(), payload.pitch());
		attackStrength = payload.attackStrength();
		poseFlags = payload.flags();
		if (PovLatencyProbe.ENABLED) LATENCY.acknowledged(payload.inputSequence(), System.nanoTime());
		if (isTakeover() && !payload.hasFlag(AgentPovPosePayload.FLAG_DEAD)) BODY_POSITION.accept(payload.x(), payload.y(), payload.z());
		if (result == PovSessionTracker.PoseResult.LOOK_RESET) PovLook.reset(payload.yaw(), payload.pitch());
	}

	private static void acceptMenu(AgentPovMenuPayload payload) {
		PovClientSession current = TRACKER.session().orElse(null);
		if (current == null || !TRACKER.matches(payload.sessionId())) return;
		silentTicks = 0;
		latestMenu = payload;
		PovScreens.onMenu(current, payload);
	}

	private static void acceptStop(Minecraft client, PovStopPayload payload) {
		if (!TRACKER.acceptStop(payload.sessionId())) return;
		endLocal(client);
		if (client.gui != null && payload.reason() != null && !payload.reason().isBlank())
			McClientCompat.overlayMessage(client, Component.literal(payload.reason()), false);
	}

	// Entry for a new session or a switch to another agent; camera ownership is captured only once.
	private static void begin(Minecraft client, PovClientSession next) {
		if (!cameraCaptured) {
			previousCamera = client.getCameraEntity();
			previousCameraType = client.options.getCameraType();
			cameraCaptured = true;
		}
		if (sessionLevel == null) sessionLevel = client.level;
		latestMenu = null;
		attackStrength = 1.0F;
		poseFlags = 0;
		hasLastPosition = false;
		discardAnchor();
		PovView.reset();
		BODY.reset();
		HANDS.reset();
		resetFollow();
		Player agent = client.level == null ? null : resolveAgent(client, next);
		// A provisional look until the first pose payload seeds the exact one.
		PovLook.reset(agent == null ? 0.0F : agent.getYHeadRot(), agent == null ? 0.0F : agent.getXRot());
	}

	private static void tick(Minecraft client) {
		boolean exit = false;
		while (EXIT_VIEW.consumeClick()) exit = true;
		if (exit) requestExit();
		PovClientSession current = TRACKER.session().orElse(null);
		if (current == null) return;
		if (client.level == null || client.player == null) return;
		if (sessionLevel == null) sessionLevel = client.level;
		else if (client.level != sessionLevel && !followLevel(client)) {
			endLocal(client);
			return;
		}
		silentTicks++;
		PovView.tick();
		Player agent = bindCamera(client, current);
		if (current.takeover() && agent != null) followServerPosition(agent);
		else BODY_POSITION.reset();
		PovHudProxy.tick(client, agent);
		updateFreeLook(client);
		// The view rotation is what the camera shows, so the hands chase exactly that; a lost agent forgets
		// the bob so the hands snap to its look when it reappears instead of swinging in from a stale one.
		// Free look hides the hands, which then reseed on the agent's look the same way.
		if (agent != null && !handsHidden()) HANDS.tick(agent.getViewXRot(1.0F), agent.getViewYRot(1.0F));
		else HANDS.reset();
		// The body stays in the world in both modes; only a takeover can end on its damage, so only then is it announced.
		if (BODY.observe(client.player.getHealth() + client.player.getAbsorptionAmount()) && current.takeover())
			overlay(client, "Your body took damage");
	}

	/**
	 * Puts the taken-over body where the server's latest pose says, once per client tick and after the level ticked
	 * entities, so vanilla's lerp toward the older tracker position is overwritten. Setting xo to the previous
	 * stream position makes the camera's partial-tick lerp run between consecutive server ticks, the same way the
	 * operator's own body renders. Nothing new this tick holds the last position instead of drifting back.
	 */
	private static void followServerPosition(Player agent) {
		if (agent != followedBody) {
			followedBody = agent;
			lastFollowed = null;
		}
		PovBodyPosition.Position next = BODY_POSITION.next();
		if (next == null) next = lastFollowed;
		// Until the first pose arrives, vanilla tracking keeps placing the body.
		if (next == null) return;
		PovBodyPosition.Position from = lastFollowed == null || distanceSqr(lastFollowed, next) > SNAP_DISTANCE_SQR
				? next : lastFollowed;
		agent.xo = from.x();
		agent.yo = from.y();
		agent.zo = from.z();
		agent.setPos(next.x(), next.y(), next.z());
		lastFollowed = next;
	}

	private static double distanceSqr(PovBodyPosition.Position a, PovBodyPosition.Position b) {
		double dx = a.x() - b.x();
		double dy = a.y() - b.y();
		double dz = a.z() - b.z();
		return dx * dx + dy * dy + dz * dz;
	}

	private static void resetFollow() {
		BODY_POSITION.reset();
		LATENCY.reset();
		followedBody = null;
		lastFollowed = null;
	}

	/** Debug-only: times a sent input frame until a pose produced after it arrives (see {@link PovLatencyProbe}). */
	public static void inputFrameSent(int sequence) {
		if (PovLatencyProbe.ENABLED) LATENCY.sent(sequence, System.nanoTime());
	}

	/**
	 * Draws the lasting way-out label in the top-left corner every frame while an agent view is active. Called from each
	 * target's HUD mixin inside the part of the HUD that F1 hides; the corner is free of chat (bottom left), effects (top
	 * right) and the action bar and hotbar (bottom centre), and the F3 screen there hides the label.
	 */
	public static void extractCornerLabel(GuiGraphicsExtractor graphics, Minecraft client) {
		PovClientSession current = TRACKER.session().orElse(null);
		// Only the F3 text screen covers this corner. Hitboxes (F3+B) and chunk borders (F3+G) also count as "debug
		// shown", yet draw nothing here, so they must not hide the way out.
		java.util.List<String> keys = PovCornerLabel.lines(current != null, current != null && current.takeover(),
				EXIT_VIEW.isUnbound(), client.debugEntries.isOverlayVisible());
		if (keys.isEmpty()) return;
		java.util.List<Component> kept = new java.util.ArrayList<>();
		int width = 0, screenWidth = client.getWindow().getGuiScaledWidth();
		for (int i = 0; i < keys.size(); i++) {
			Component line = cornerLine(client, keys.get(i), current.takeover());
			int lineWidth = client.font.width(line);
			if (!PovCornerLabel.keep(i, LABEL_MARGIN + lineWidth + LABEL_PADDING, screenWidth)) break;
			kept.add(line);
			width = Math.max(width, lineWidth);
		}
		Component[] lines = kept.toArray(Component[]::new);
		int lineHeight = client.font.lineHeight + LABEL_PADDING;
		graphics.fill(LABEL_MARGIN - LABEL_PADDING, LABEL_MARGIN - LABEL_PADDING, LABEL_MARGIN + width + LABEL_PADDING,
				LABEL_MARGIN + lines.length * lineHeight, LABEL_BACKDROP);
		for (int i = 0; i < lines.length; i++)
			graphics.text(client.font, lines[i], LABEL_MARGIN, LABEL_MARGIN + i * lineHeight, LABEL_TEXT, false);
	}

	private static Component cornerLine(Minecraft client, String key, boolean takeover) {
		if (PovCornerLabel.LEAVE_KEY.equals(key)) return Component.translatable(key, EXIT_VIEW.getTranslatedKeyMessage());
		if (PovCornerLabel.LOOK_AROUND.equals(key)) return Component.translatable(key, client.options.keyShift.getTranslatedKeyMessage());
		return Component.translatable(key, PovCornerLabel.commandMode(takeover));
	}

	private static void overlay(Minecraft client, String message) {
		overlay(client, Component.literal(message));
	}

	private static void overlay(Minecraft client, Component message) {
		if (client.gui != null) McClientCompat.overlayMessage(client, message, false);
	}

	private static Player bindCamera(Minecraft client, PovClientSession current) {
		Player agent = resolveAgent(client, current);
		Entity target;
		if (agent != null) {
			TRACKER.entityFound();
			discardAnchor();
			hasLastPosition = true;
			lastX = agent.getX();
			lastEyeY = agent.getEyeY();
			lastZ = agent.getZ();
			target = agent;
		} else {
			// A far-away agent is paired only after its chunk arrives, so the first bind of a view is a wait, not a loss.
			if (TRACKER.entityMissing()) overlay(client, (hasLastPosition ? "Signal lost - waiting for " : "Waiting for ")
					+ (current.agentName().isBlank() ? "the agent" : current.agentName()));
			target = anchor(client);
		}
		PovView.bind(target, current.takeover());
		if (target != null && client.getCameraEntity() != target) setCamera(client, target);
		if (target == null) {
			// Nothing known to look at yet: never leave the camera on a removed entity.
			Entity camera = client.getCameraEntity();
			if (camera == null || camera.isRemoved() || camera.level() != client.level) setCamera(client, client.player);
		}
		if (!client.options.getCameraType().isFirstPerson()) client.options.setCameraType(CameraType.FIRST_PERSON);
		return agent;
	}

	// Re-resolved every tick by UUID so respawns and re-tracking rebind automatically.
	private static Player resolveAgent(Minecraft client, PovClientSession current) {
		if (client.level == null) return null;
		Player candidate = client.level.getPlayerByUUID(current.agentUuid());
		if (candidate == null || candidate == client.player || candidate.isRemoved()) return null;
		String name = candidate.getGameProfile().name();
		boolean agent = AgentIdentity.offlinePlayerUuid(name).equals(candidate.getUUID())
				|| AgentControlClient.isAgentPlayer(name)
				|| name.equalsIgnoreCase(current.agentName());
		return agent ? candidate : null;
	}

	// Signal lost: hold the view at the agent's last eye position on a client-side marker entity.
	private static Entity anchor(Minecraft client) {
		if (!hasLastPosition || client.level == null) return null;
		return SIGNAL_ANCHOR.hold(client.level, lastX, lastEyeY, lastZ, PovView.currentYaw(), PovView.currentPitch());
	}

	private static void discardAnchor() {
		SIGNAL_ANCHOR.discard();
	}

	private static void setCamera(Minecraft client, Entity entity) {
		client.setCameraEntity(entity);
		CameraEyeHeightAccessor camera = (CameraEyeHeightAccessor) McClientCompat.mainCamera(client);
		float height = entity == null ? 0.0F : entity.getEyeHeight();
		camera.mineagen$setEyeHeight(height);
		camera.mineagen$setEyeHeightOld(height);
	}

	/**
	 * The server moved a spectator's body into the agent's new level (or home again): keep the session and let the next
	 * bind find the agent there. What belonged to the old level goes: the signal-loss marker and the last position it
	 * would park the camera at. False for a takeover, which still ends on a level change.
	 */
	private static boolean followLevel(Minecraft client) {
		if (!TRACKER.keepsAcrossLevelChange() || client.level == null || client.player == null) return false;
		sessionLevel = client.level;
		hasLastPosition = false;
		discardAnchor();
		resetFollow();
		HANDS.reset();
		// The old local player is gone; exit restores the camera to the new one.
		if (cameraCaptured) previousCamera = client.player;
		return true;
	}

	// Server stop, disconnect, level change or a silent server: restore everything the view changed.
	private static void endLocal(Minecraft client) {
		boolean active = TRACKER.clear();
		latestState = null;
		latestMenu = null;
		attackStrength = 1.0F;
		poseFlags = 0;
		silentTicks = 0;
		hasLastPosition = false;
		BODY.reset();
		HANDS.reset();
		resetFollow();
		PovView.reset();
		PovLook.reset(0.0F, 0.0F);
		PovHudProxy.clear();
		discardAnchor();
		if (active) PovScreens.closeAll();
		restoreCamera(client);
		// LocalPlayer stops chasing its own bob while it is not the camera, so without this the operator's
		// hands would swing in from where they looked before the view started.
		LocalPlayer operator = client.player;
		if (operator != null) {
			operator.xBob = operator.xBobO = operator.getXRot();
			operator.yBob = operator.yBobO = operator.getYRot();
		}
		sessionLevel = null;
	}

	private static void restoreCamera(Minecraft client) {
		if (!cameraCaptured) return;
		Entity restore = previousCamera;
		previousCamera = null;
		cameraCaptured = false;
		if (restore == null || restore.isRemoved() || restore.level() != client.level
				|| (restore instanceof LocalPlayer && restore != client.player)) restore = client.player;
		if (client.level == null || (restore != null && (restore.isRemoved() || restore.level() != client.level))) restore = null;
		setCamera(client, restore);
		if (previousCameraType != null) {
			client.options.setCameraType(previousCameraType);
			previousCameraType = null;
		}
	}
}
