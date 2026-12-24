package dev.agaminggod.mineagen.client.gui.ground;

import dev.agaminggod.mineagen.client.mixin.GuiGraphicsExtractorAccessor;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.util.Util;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix3f;
import org.joml.Matrix3x2f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The window on the bot: the blocks round it cut open like a doll's house, and its body in the middle. The picture is
 * redrawn only when the bot enters another block or something near it changes; in between it is only moved. Nothing
 * runs unless {@link #draw} is called.
 */
public final class GroundWindow {
	private static final Logger LOGGER = LoggerFactory.getLogger(GroundWindow.class);
	/** Block edge as part of the window's height, and of its width so that the ground reaches both sides; feet as part of its height. */
	private static final float EDGE = 62F / 408F;
	private static final float EDGE_ACROSS = 62F / 1824F;
	private static final float FEET = .70F;
	private static final int BACKGROUND = 0xFF09080B;
	private static final int STILL = 0xA626252B;
	/** Ticks between two looks at the same place, and between two pictures while the bot moves. */
	private static final int LOOK_EVERY = 5;
	private static final int MOVE_EVERY = 3;
	private static final int FAR_EVERY = 100;
	private static final long TURN_AFTER_NANOS = 4_000_000_000L;

	private final AtomicReference<GroundMesh> finished = new AtomicReference<>();
	private volatile boolean working;
	private static final long TRY_AGAIN_NANOS = 5_000_000_000L;

	/** When a picture last could not be built, by another mod's block for example; 0 for never. */
	private volatile long failedAt;
	private final GroundWeather weather = new GroundWeather();
	private GroundBuilder builder = new GroundBuilder();
	private GroundMesh shown;
	private LivingEntity body;
	private ClientLevel level;
	private BlockPos centre;
	private long lookedAt;
	private GroundFar farGround;
	private BlockPos farFrom;
	private GroundCamera farCamera;
	private long farAt;
	private long turnedAt;
	/** Where the picture's middle block lies now, seen from the bot, in interface pixels. */
	private float movedRight;
	private float movedDown;
	private double cameraY;
	private Vec3 last;
	private long frameAt;

	public void draw(GuiGraphicsExtractor graphics, int x0, int y0, int x1, int y1, LivingEntity entity) {
		Minecraft minecraft = Minecraft.getInstance();
		graphics.fill(x0, y0, x1, y1, BACKGROUND);
		if (entity == null || minecraft.level == null) return;
		if (entity != body && (body == null || entity.getId() != body.getId() || level != minecraft.level)) forget();
		body = entity;
		level = minecraft.level;
		float partial = minecraft.getDeltaTracker().getGameTimeDeltaPartialTick(false);
		Vec3 at = entity.getPosition(partial);
		int scale = minecraft.getWindow().getGuiScale();
		float edge = edge(x1 - x0, y1 - y0, scale);
		follow(entity, at.y);
		GroundMesh fresh = finished.getAndSet(null);
		if (fresh != null) {
			if (shown == null || shown.camera != fresh.camera) turnedAt = System.nanoTime();
			shown = fresh;
		}
		look(entity, at, edge);
		if (shown == null) return;
		backdrop(graphics, x0, y0, x1, y1);
		last = at;
		place(graphics, x0, y0, x1, y1, scale, at);
		body(graphics, x0, y0, x1, y1, (float) edge / scale, (float) (at.y - cameraY), entity, partial);
		weather.draw(((GuiGraphicsExtractorAccessor) (Object) graphics).mineagen$guiRenderState(), new Matrix3x2f(graphics.pose()), new ScreenRectangle(x0, y0, x1 - x0, y1 - y0),
				level, shown, (x0 + x1) / 2F + movedRight, y0 + (y1 - y0) * FEET + movedDown, edge / scale, partial);
	}

	/** The last picture without its bot, greyed; false when there is none. */
	public boolean drawStill(GuiGraphicsExtractor graphics, int x0, int y0, int x1, int y1) {
		Minecraft minecraft = Minecraft.getInstance();
		int scale = minecraft.getWindow().getGuiScale();
		// A picture belongs to one world and one window size.
		if (shown == null || last == null || level != minecraft.level || shown.edge != edge(x1 - x0, y1 - y0, scale)) return false;
		backdrop(graphics, x0, y0, x1, y1);
		place(graphics, x0, y0, x1, y1, scale, last);
		graphics.fill(x0, y0, x1, y1, STILL);
		return true;
	}

	/** What shows where the ground ends: the haze and above it the sky, or in a cave the dark. */
	private void backdrop(GuiGraphicsExtractor graphics, int x0, int y0, int x1, int y1) {
		if (shown.dark()) {
			graphics.fill(x0, y0, x1, y1, BACKGROUND);
			return;
		}
		Vector3f sky = shown.light.sky, haze = shown.light.haze;
		graphics.fillGradient(x0, y0, x1, y0 + Math.round((y1 - y0) * FEET), GroundLight.pack(sky.x, sky.y, sky.z), GroundLight.pack(haze.x, haze.y, haze.z));
		graphics.fill(x0, y0 + Math.round((y1 - y0) * FEET), x1, y1, GroundLight.pack(haze.x, haze.y, haze.z));
	}

	private static float edge(int width, int height, int scale) {
		return Math.max(height * EDGE, width * EDGE_ACROSS) * scale;
	}

	private void forget() {
		builder = new GroundBuilder();
		shown = null;
		centre = null;
		farFrom = null;
		farGround = null;
		finished.set(null);
	}

	/** The picture follows the bot's height gently, so a jump moves the bot and not the ground. */
	private void follow(LivingEntity entity, double y) {
		long now = System.nanoTime();
		double seconds = Math.min(.25, (now - frameAt) / 1e9);
		frameAt = now;
		if (shown == null || Math.abs(y - cameraY) > 3) cameraY = y;
		else if (entity.onGround() || Math.abs(y - cameraY) > 1.3) cameraY += (y - cameraY) * Math.min(1, seconds * 8);
	}

	private void look(LivingEntity entity, Vec3 at, float edge) {
		if (working || failedAt != 0 && System.nanoTime() - failedAt < TRY_AGAIN_NANOS) return;
		long now = level.getGameTime();
		// Feet sink a little into soul sand, mud and paths; the bot is in the block above those.
		BlockPos feet = BlockPos.containing(at.x, at.y + .2, at.z);
		boolean jumping = centre != null && feet.getX() == centre.getX() && feet.getZ() == centre.getZ() && !entity.onGround()
				&& Math.abs(at.y - centre.getY()) < 1.6;
		boolean moved = !feet.equals(centre) && !jumping || shown == null || shown.edge != edge;
		if (now >= lookedAt && now - lookedAt < (moved ? MOVE_EVERY : LOOK_EVERY)) return;
		lookedAt = now;
		if (moved) centre = feet;
		GroundCells cells = new GroundCells(level, centre);
		GroundMesh before = shown;
		GroundBuilder using = builder;
		Vec3 eye = entity.getEyePosition();
		GroundLight light = GroundLight.at(level, eye);
		float yaw = entity.getYRot();
		GroundFar far = far(before);
		BlockStateModelSet models = Minecraft.getInstance().getModelManager().getBlockStateModelSet();
		boolean mayTurn = System.nanoTime() - turnedAt > TURN_AFTER_NANOS;
		working = true;
		Util.backgroundExecutor().execute(() -> {
			try {
				boolean same = before != null && before.edge == edge && before.light.look == light.look && before.far == (far == null ? 0 : far.key) && before.models == models;
				boolean changed = cells.unpack(same ? before.cells : null);
				if (!changed) return;
				GroundMesh made = using.build(cells, edge, light, far, eye, yaw, before, models, mayTurn);
				if (using == builder) finished.set(made);
			} catch (RuntimeException | Error error) {
				if (failedAt == 0) LOGGER.warn("The control center's window on the bot could not build its picture; it tries again every few seconds", error);
				failedAt = System.nanoTime();
			} finally {
				working = false;
			}
		});
	}

	/** The land below a high place, from the corner the window looks from; looked up anew when the bot has moved and every few seconds. */
	private GroundFar far(GroundMesh before) {
		if (before == null || before.cells.indoors) return null;
		long now = level.getGameTime();
		if (!centre.equals(farFrom) || farCamera != before.camera || now < farAt || now - farAt > FAR_EVERY) {
			farFrom = centre;
			farCamera = before.camera;
			farAt = now;
			farGround = GroundFar.of(level, centre, before.camera, GroundFar.land(level, centre));
		}
		return farGround;
	}

	private void place(GuiGraphicsExtractor graphics, int x0, int y0, int x1, int y1, int scale, Vec3 at) {
		GroundCamera camera = shown.camera;
		float dx = (float) (at.x - shown.cells.x - .5), dz = (float) (at.z - shown.cells.z - .5);
		float a = camera.a(dx, dz), b = camera.b(dx, dz), y = (float) (cameraY - shown.cells.y);
		int right = Math.round(-(a - b) * GroundCamera.ACROSS * shown.edge);
		int down = Math.round(-((a + b) * GroundCamera.DOWN - y * GroundCamera.UP) * shown.edge);
		movedRight = (float) right / scale;
		movedDown = (float) down / scale;
		int margin = Mth.ceil(shown.edge * 1.6F / scale);
		float originY = Math.round((margin + (y1 - y0) * FEET) * scale);
		ScreenRectangle window = new ScreenRectangle(x0, y0, x1 - x0, y1 - y0);
		Matrix3x2f pose = new Matrix3x2f(graphics.pose()).translate(movedRight, movedDown);
		((GuiGraphicsExtractorAccessor) (Object) graphics).mineagen$guiRenderState().addPicturesInPictureState(new GroundPictureState(shown, originY,
				x0 - margin, y0 - margin, x1 + margin, y1 + margin, 1F / scale, pose, window));
	}

	/** The bot's own body, seen from the same corner as the ground. */
	private void body(GuiGraphicsExtractor graphics, int x0, int y0, int x1, int y1, float edge, float above, LivingEntity entity, float partial) {
		EntityRenderer<? super LivingEntity, ?> renderer = Minecraft.getInstance().getEntityRenderDispatcher().getRenderer(entity);
		EntityRenderState state = renderer.createRenderState(entity, partial);
		state.lightCoords = 0xF000F0;
		state.shadowPieces.clear();
		state.outlineColor = 0;
		state.nameTag = null;
		state.scoreText = null;
		GroundCamera camera = shown.camera;
		Vector3f right = new Vector3f(camera.ax - camera.bx, 0, camera.az - camera.bz).mul(GroundCamera.ACROSS);
		Vector3f down = new Vector3f((camera.ax + camera.bx) * GroundCamera.DOWN, -GroundCamera.UP, (camera.az + camera.bz) * GroundCamera.DOWN);
		Vector3f into = new Vector3f(right).cross(down);
		Quaternionf rotation = new Matrix3f(right, down, into).transpose().getNormalizedRotation(new Quaternionf());
		int middle = (x0 + x1) / 2, feet = Math.round(y0 + (y1 - y0) * FEET), half = Math.round(edge * 1.6F);
		int centreY = feet - Math.round(edge * .8F);
		graphics.enableScissor(x0, y0, x1, y1);
		graphics.entity(state, edge, new Vector3f(0F, (feet - centreY) / edge - above * GroundCamera.UP, 0F), rotation, null,
				middle - half, centreY - half, middle + half, centreY + half);
		graphics.disableScissor();
	}
}
