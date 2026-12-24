package dev.agaminggod.mineagen.client.gui.ground;

import dev.agaminggod.mineagen.client.compat.RealGroundRenderer;
import dev.agaminggod.mineagen.client.mixin.GuiGraphicsExtractorAccessor;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.util.Util;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix3f;
import org.joml.Matrix3x2f;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.joml.Vector4f;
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
	/** Blocks drawn beyond the bot and between it and the viewer. */
	private static final float BEHIND = 200F;
	private static final float BEFORE = 60F;
	private static final RealGroundLife.Life NOBODY = new RealGroundLife.Life(List.of(), List.of(), null, 0);
	private static final float NEVER = 1_000F;
	private static final Vector4f DARK = new Vector4f(.035F, .031F, .043F, 1F);
	private static final int BACKGROUND = 0xFF09080B;
	private static final int STILL = 0xA626252B;
	/** Ticks between two looks at the same place, and between two pictures while the bot moves. */
	private static final int LOOK_EVERY = 5;
	private static final int MOVE_EVERY = 3;
	private static final int FAR_EVERY = 100;
	private static final long TURN_AFTER_NANOS = 4_000_000_000L;
	/** At most 30 pictures a second by the game's own renderer; the frames between show the last one again. */
	private static final long PICTURE_NANOS = 1_000_000_000L / 30;
	private static final float ROOF_FADE = 20F;
	static final double EYES = 1.6;
	/** Ticks after which a player sees under water as well as it ever will. */
	private static final long USED_TO_WATER = 600;

	private final AtomicReference<GroundMesh> finished = new AtomicReference<>();
	private volatile boolean working;
	private static final long TRY_AGAIN_NANOS = 5_000_000_000L;
	private static final long SOON_AGAIN_NANOS = 500_000_000L;
	/** So many pictures in a row that could not be built mean that the game's own drawing does not work here. */
	private static final int BUILDS = 3;

	/** When a picture last could not be built, by another mod's block for example; 0 for never. */
	private volatile long failedAt;
	/** How many builds for the game's own renderer have failed since the last good one: land that the game is just replacing can fail once. */
	private volatile int failedBuilds;
	/** Rain over the plain picture; the game's own renderer has it in the picture. */
	private final GroundWeather weather = new GroundWeather();
	private final RealGroundSpecks specks = new RealGroundSpecks();
	private GroundBuilder builder = new GroundBuilder();
	private GroundMesh shown;
	private LivingEntity body;
	private ClientLevel level;
	private BlockPos centre;
	/** In game time, which stands still while the game is paused; {@link #NOT_YET} looks again whatever the time. */
	private long lookedAt = NOT_YET;
	private static final long NOT_YET = Long.MAX_VALUE;
	/** Whether the game's own renderer was still at work here at the last frame. */
	private boolean byTheGame = true;
	private long farAt;
	private long turnedAt;
	private final RealGroundLife life = new RealGroundLife();
	/** Where the picture's middle block lies now, seen from the bot, in interface pixels. */
	private float movedRight;
	private float movedDown;
	/** How used to water the bot's eyes are, in ticks, and the game time that is from: a tick more for each in the water, ten less for each out of it. */
	private long wet;
	private long wetAt;
	/** The light at the last look; a picture by the game's own renderer takes it as it changes. */
	private GroundLight lightNow;
	/** The last picture by the game's own renderer, its size in real pixels, and when the next one may be drawn. */
	private RealGroundState picture;
	private int pictureWidth;
	private int pictureHeight;
	private long pictureDue;
	private double cameraY;
	private Vec3 last;
	private long frameAt;

	public GroundWindow() {
		RealGroundRenderer.again();
	}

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
		boolean again = again(x0, y0, x1, y1, scale);
		// New ground waits for the next picture.
		GroundMesh fresh = again ? null : finished.getAndSet(null);
		if (fresh != null) {
			if (shown == null || shown.camera != fresh.camera) turnedAt = System.nanoTime();
			shown = fresh;
		}
		// The game's own drawing has just failed: start again with the plain picture.
		if (!RealGroundRenderer.works() && (byTheGame || shown != null && shown.real != null)) {
			byTheGame = false;
			forget();
		}
		look(entity, at, edge);
		if (shown == null) return;
		last = at;
		if (again && picture != null) {
			show(graphics, picture.at(x0, y0, x1, y1, new Matrix3x2f(graphics.pose())));
		} else if (shown.real != null) {
			try {
				real(graphics, x0, y0, x1, y1, scale, edge, at, partial, life.life(entity, shown.cells, shown.real.blocks.far, shown.real.blocks.things, shown.camera, partial));
			} catch (RuntimeException | LinkageError error) {
				RealGroundRenderer.fail(error);
				return;
			}
		} else {
			backdrop(graphics, x0, y0, x1, y1);
			place(graphics, x0, y0, x1, y1, scale, at);
			body(graphics, x0, y0, x1, y1, (float) edge / scale, (float) (at.y - cameraY), entity, partial);
		}
		if (shown.real != null) return;
		weather.draw(((GuiGraphicsExtractorAccessor) (Object) graphics).mineagen$guiRenderState(), new Matrix3x2f(graphics.pose()), new ScreenRectangle(x0, y0, x1 - x0, y1 - y0),
				level, shown, (x0 + x1) / 2F + movedRight, y0 + (y1 - y0) * FEET + movedDown, edge / scale, partial);
	}

	/** The last picture without its bot, greyed; false when there is none. */
	public boolean drawStill(GuiGraphicsExtractor graphics, int x0, int y0, int x1, int y1) {
		Minecraft minecraft = Minecraft.getInstance();
		int scale = minecraft.getWindow().getGuiScale();
		// A picture belongs to one world and one window size.
		if (shown == null || last == null || level != minecraft.level) return false;
		float edge = edge(x1 - x0, y1 - y0, scale);
		if (shown.real == null ? shown.edge != edge : !RealGroundRenderer.works()) return false;
		if (picture != null && picture.bodies().isEmpty() && sameSize(x0, y0, x1, y1, scale)) {
			show(graphics, picture.at(x0, y0, x1, y1, new Matrix3x2f(graphics.pose())));
		} else if (shown.real != null) {
			try {
				real(graphics, x0, y0, x1, y1, scale, edge, last, 0F, NOBODY);
			} catch (RuntimeException | LinkageError error) {
				RealGroundRenderer.fail(error);
				return false;
			}
		} else {
			backdrop(graphics, x0, y0, x1, y1);
			place(graphics, x0, y0, x1, y1, scale, last);
		}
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
		lookedAt = NOT_YET;
		picture = null;
		lightNow = null;
		finished.set(null);
		life.forget();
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
		if (working || failedAt != 0 && System.nanoTime() - failedAt < (failedBuilds > 0 ? SOON_AGAIN_NANOS : TRY_AGAIN_NANOS)) return;
		long now = level.getGameTime();
		// Feet sink a little into soul sand, mud and paths; the bot is in the block above those.
		BlockPos feet = BlockPos.containing(at.x, at.y + .2, at.z);
		boolean jumping = centre != null && feet.getX() == centre.getX() && feet.getZ() == centre.getZ() && !entity.onGround()
				&& Math.abs(at.y - centre.getY()) < 1.6;
		boolean moved = !feet.equals(centre) && !jumping || shown == null || shown.real == null && shown.edge != edge;
		if (failedBuilds == 0 && now >= lookedAt && now - lookedAt < (moved ? MOVE_EVERY : LOOK_EVERY)) return;
		lookedAt = now;
		if (moved) centre = feet;
		GroundCells cells = new GroundCells(level, centre);
		GroundMesh before = shown;
		GroundBuilder using = builder;
		Vec3 eye = entity.getEyePosition();
		GroundLight light = GroundLight.at(level, eye, wetTicks(eye, now));
		lightNow = light;
		float yaw = entity.getYRot();
		boolean lookFar = failedBuilds > 0 || now < farAt || now - farAt > FAR_EVERY;
		if (lookFar) farAt = now;
		BlockStateModelSet models = Minecraft.getInstance().getModelManager().getBlockStateModelSet();
		SectionCompiler compiler = compiler();
		boolean mayTurn = System.nanoTime() - turnedAt > TURN_AFTER_NANOS;
		working = true;
		Util.backgroundExecutor().execute(() -> {
			try {
				boolean same = before != null && before.models == models && (before.real != null || before.edge == edge && before.light.look == light.look);
				boolean changed = cells.unpack(same ? before.cells : null);
				// Land comes or goes at the far end when the player changes how far the game shows.
				if (!changed && before.light.landEnd() == light.landEnd() && !(lookFar && GroundFar.changed(before))) {
					if (lookFar) built();
					return;
				}
				GroundMesh made = using.build(cells, edge, light, eye, yaw, before, models, mayTurn, compiler);
				built();
				if (using == builder) finished.set(made);
			} catch (RuntimeException | Error error) {
				if (compiler != null) {
					// The last picture stays until the next try.
					if (failedBuilds == 0) LOGGER.warn("The control center's window on the bot could not build a picture; it tries again in a moment", error);
					failedAt = System.nanoTime();
					if (++failedBuilds < BUILDS) return;
					built();
					RealGroundRenderer.fail(error);
					return;
				}
				if (failedAt == 0) LOGGER.warn("The control center's window on the bot could not build its picture; it tries again every few seconds", error);
				failedAt = System.nanoTime();
			} finally {
				working = false;
			}
		});
	}

	/** How used to water the bot's eyes are, below 0 while they are out of it; a window that opens on them there takes them to be fully so. */
	private long wetTicks(Vec3 eye, long now) {
		boolean in = GroundLight.inWater(level, eye);
		wet = lightNow == null ? in ? USED_TO_WATER : 0 : wetter(wet, in, Math.max(0, now - wetAt));
		wetAt = now;
		return in ? wet : -1;
	}

	/** The game's own count of it, so many ticks later. */
	static long wetter(long wet, boolean in, long ticks) {
		return Math.clamp(in ? wet + ticks : wet - 10 * ticks, 0, USED_TO_WATER);
	}

	private void built() {
		failedBuilds = 0;
		failedAt = 0;
	}

	/** The game's own maker of block pictures, or null where the plain picture has to do. */
	private static SectionCompiler compiler() {
		if (!RealGroundRenderer.works()) return null;
		try {
			return RealGroundRenderer.compiler(Minecraft.getInstance());
		} catch (RuntimeException | LinkageError error) {
			RealGroundRenderer.fail(error);
			return null;
		}
	}

	/** Whether it is too early for another picture, so that the last one is shown again. */
	private boolean again(int x0, int y0, int x1, int y1, int scale) {
		return picture != null && sameSize(x0, y0, x1, y1, scale) && System.nanoTime() < pictureDue;
	}

	private boolean sameSize(int x0, int y0, int x1, int y1, int scale) {
		return pictureWidth == (x1 - x0) * scale && pictureHeight == (y1 - y0) * scale;
	}

	private static void show(GuiGraphicsExtractor graphics, RealGroundState state) {
		((GuiGraphicsExtractorAccessor) (Object) graphics).mineagen$guiRenderState().addPicturesInPictureState(state);
	}

	/** One picture by the game's own renderer. The camera moves by whole pixels, or the ground would shimmer. */
	private void real(GuiGraphicsExtractor graphics, int x0, int y0, int x1, int y1, int scale, float edge, Vec3 at, float partial, RealGroundLife.Life life) {
		GroundCamera corner = shown.camera;
		double rx = (corner.ax - corner.bx) * GroundCamera.ACROSS, rz = (corner.az - corner.bz) * GroundCamera.ACROSS;
		double ux = -(corner.ax + corner.bx) * GroundCamera.DOWN, uy = GroundCamera.UP, uz = -(corner.az + corner.bz) * GroundCamera.DOWN;
		double right = (rx * at.x + rz * at.z) * edge, up = (ux * at.x + uy * cameraY + uz * at.z) * edge;
		right = (Math.rint(right) - right) / edge;
		up = (Math.rint(up) - up) / edge;
		Vec3 camera = new Vec3(at.x + rx * right + ux * up, cameraY + uy * up, at.z + rz * right + uz * up);
		float width = (x1 - x0) * scale / edge, height = (y1 - y0) * scale / edge;
		Matrix4f flat = RealGroundRenderer.flat(-width / 2, width / 2, -height * (1 - FEET), height * FEET, BEFORE, BEHIND);
		float yaw = (float) Math.toDegrees(Math.atan2(corner.ax + corner.bx, -(corner.az + corner.bz)));
		BlockPos cracked = life.cracked();
		// As the window shows it: nothing while the block is cut away.
		BlockState crackedBlock = cracked == null ? null : shown.real.blocks.state(cracked.getX() - shown.cells.x, cracked.getY() - shown.cells.y, cracked.getZ() - shown.cells.z);
		if (crackedBlock != null && crackedBlock.getRenderShape() != RenderShape.MODEL) cracked = null;
		specks.follow(level, at.add(0, EYES, 0));
		Matrix4f view = RealGroundMesh.view(corner);
		long now = System.nanoTime();
		// In step with the last one, so that frames that come a little early or late still make 30 a second.
		pictureDue = Math.max(pictureDue, now - PICTURE_NANOS / 2) + PICTURE_NANOS;
		pictureWidth = (x1 - x0) * scale;
		pictureHeight = (y1 - y0) * scale;
		picture = new RealGroundState(now, shown.real, camera, view, flat, yaw,
				shown.dark(), haze(), RealGroundSky.over(shown, lightNow == null ? shown.light : lightNow, camera.y, pictureHeight, pictureHeight * (1 - FEET), edge), level.getGameTime(), partial, life.bodies(), life.chests(), cracked, crackedBlock, life.crack(),
				specks.quads(shown.real.blocks, camera, yaw, view.getNormalizedRotation(new Quaternionf()).conjugate(), partial), x0, y0, x1, y1,
				new Matrix3x2f(graphics.pose()), new ScreenRectangle(x0, y0, x1 - x0, y1 - y0));
		show(graphics, picture);
	}

	/** Under a roof the ground fades out just before the window's own reach ends, past the corners of the picture; under the sky and in the Nether it meets the game's haze. */
	private RealGroundState.Haze haze() {
		GroundLight light = lightNow == null ? shown.light : lightNow;
		boolean dark = shown.dark() && !light.inWater;
		Vector4f colour = dark ? DARK : new Vector4f(light.haze, 1F);
		if (dark) return new RealGroundState.Haze(colour, ROOF_FADE, GroundBuilder.SPAN, NEVER, NEVER + 1);
		if (shown.cells.indoors && !level.dimensionType().hasCeiling()) return new RealGroundState.Haze(colour, light.hazeStart, light.hazeEnd, ROOF_FADE, GroundBuilder.SPAN);
		return new RealGroundState.Haze(colour, light.hazeStart, light.hazeEnd, light.land - light.landEdge(), light.land);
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
