package dev.agaminggod.mineagen.client.gui;

import com.mojang.blaze3d.vertex.VertexConsumer;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import org.joml.Matrix3x2f;
import org.joml.Matrix3x2fStack;
import org.joml.Matrix3x2fc;
import org.joml.Vector2f;

/**
 * Every small sign goes to the game as one piece and looks exactly like the same sign drawn run by run with the game's own fill.
 * Runs inside Fabric (ClientMixinVerification), because the signs reach the interface through a mixin.
 */
public final class PixelMarkVerification {
	private static final int SIDE = 34, AT = 10, BACKDROP = 0xFF304050;
	private static final int[] COLORS = {0xFFFFFFFF, 0xFFE05050, 0x80FF8800, 0x01FFFFFF, 0x00FFFFFF};

	private PixelMarkVerification() {
	}

	private interface Scene {
		void draw(GuiGraphicsExtractor graphics) throws Exception;
	}

	public static int verify() throws Exception {
		List<Consumer<Matrix3x2fStack>> poses = List.of(pose -> { }, pose -> pose.translate(3, -2), pose -> pose.translate(-6, -5).scale(1.5F),
				pose -> pose.translate(4.25F, 3.5F).scale(.75F, 1.25F), pose -> pose.rotateAbout(.35F, AT + 3, AT + 3));
		// Left, top, right, bottom: the whole sign, a cut through it, a sliver beside it, all of it cut away.
		int[][] cuts = {null, {AT + 2, AT + 1, AT + 5, AT + 5}, {AT - 1, 0, AT, SIDE}, {0, 0, 4, 4}};
		int compared = 0;
		for (PixelMark mark : PixelMark.values()) for (int color : COLORS) for (boolean rimmed : new boolean[]{false, true}) {
			for (int pose = 0; pose < poses.size(); pose++) for (int cut = 0; cut < cuts.length; cut++) {
				Consumer<Matrix3x2fStack> place = poses.get(pose);
				int[] limit = cuts[cut];
				String name = mark + " " + Integer.toHexString(color) + (rimmed ? " rimmed" : "") + " pose " + pose + " cut " + cut;
				Scene now = graphics -> { if (rimmed) mark.drawRimmed(graphics, AT, AT, color); else mark.draw(graphics, AT, AT, color); };
				Scene before = graphics -> runByRun(graphics, mark, AT, AT, color, rimmed);
				List<GuiElementRenderState> one = drawn(place, limit, now), many = drawn(place, limit, before);
				check(one.size() == 1 || one.isEmpty() && many.isEmpty(), name + " is one piece when something of it shows, got " + one.size() + " for " + many.size());
				if (color >>> 24 == 0 && !rimmed || cut == 3 && pose < 2) check(one.isEmpty(), name + " is left out when nothing of it can show");
				if (!many.isEmpty()) for (GuiElementRenderState piece : one) check(piece.pipeline() == RenderPipelines.GUI && piece.textureSetup().equals(TextureSetup.noTexture())
						&& java.util.Objects.equals(piece.scissorArea(), many.getFirst().scissorArea()), name + " is drawn the way the game's fill is");
				int scale = 1 + compared % 4;
				// Under it, beside it and over it: whole and see-through neighbours that must stay in their order.
				check(Arrays.equals(paint(drawn(place, limit, among(before)), scale), paint(drawn(place, limit, among(now)), scale)), name + " looks the same at interface size " + scale);
				compared++;
			}
		}
		// The count that decides the cost: a page with a sign for each of 16 bots.
		List<GuiElementRenderState> page = drawn(pose -> { }, null, graphics -> {
			for (int bot = 0; bot < 16; bot++) PixelMark.values()[bot].drawRimmed(graphics, bot * 20, AT, 0xFFFFFFFF);
		});
		check(page.size() == 16, "16 signs are 16 pieces, got " + page.size());
		return compared;
	}

	private static Scene among(Scene sign) {
		return graphics -> {
			graphics.fill(0, 0, SIDE, SIDE, BACKDROP);
			graphics.fill(AT - 3, AT + 2, AT + 4, AT + 4, 0x9020C040);
			PixelMark.BARS.draw(graphics, AT - 4, AT - 3, 0xC0FFFF00);
			sign.draw(graphics);
			graphics.fill(AT + 3, AT - 2, AT + 5, AT + 9, 0x60C02040);
			PixelMark.RING.drawRimmed(graphics, AT + 4, AT + 4, 0xFF10E0FF);
			graphics.fill(AT + 7, AT + 7, AT + 12, AT + 12, 0xFF8040C0);
		};
	}

	/** How the signs were drawn before: one fill for every run of pixels. */
	private static void runByRun(GuiGraphicsExtractor graphics, PixelMark mark, int x, int y, int color, boolean rimmed) throws Exception {
		if (rimmed) {
			for (int dx = -1; dx <= 1; dx++) for (int dy = -1; dy <= 1; dy++) if (dx != 0 || dy != 0) fills(graphics, mark, x + dx, y + dy, ConsoleTheme.EDGE_DARK);
		} else {
			fills(graphics, mark, x + 1, y + 1, (color & 0xFF000000) | (color & 0xFCFCFC) >> 2);
		}
		fills(graphics, mark, x, y, color);
	}

	private static void fills(GuiGraphicsExtractor graphics, PixelMark mark, int x, int y, int color) throws Exception {
		if ((color >>> 24) == 0) return;
		int[] runs = (int[]) read(PixelMark.class, "runs", mark);
		for (int i = 0; i < runs.length; i += 3) graphics.fill(x + runs[i], y + runs[i + 2], x + runs[i + 1], y + runs[i + 2] + 1, color);
	}

	/** What the game would draw, lowest first. */
	private static List<GuiElementRenderState> drawn(Consumer<Matrix3x2fStack> place, int[] limit, Scene scene) throws Exception {
		GuiRenderState state = new GuiRenderState();
		GuiGraphicsExtractor graphics = graphics(state);
		if (limit != null) graphics.enableScissor(limit[0], limit[1], limit[2], limit[3]);
		place.accept(graphics.pose());
		scene.draw(graphics);
		List<GuiElementRenderState> pieces = new ArrayList<>();
		state.forEachElement(pieces::add, GuiRenderState.TraverseRange.ALL);
		return pieces;
	}

	/** The game's own drawing list, without the running game its constructor asks for. */
	private static GuiGraphicsExtractor graphics(GuiRenderState state) throws Exception {
		Field handle = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
		handle.setAccessible(true);
		GuiGraphicsExtractor graphics = (GuiGraphicsExtractor) ((sun.misc.Unsafe) handle.get(null)).allocateInstance(GuiGraphicsExtractor.class);
		Constructor<?> cuts = GuiGraphicsExtractor.ScissorStack.class.getDeclaredConstructors()[0];
		cuts.setAccessible(true);
		set(graphics, "pose", new Matrix3x2fStack(16));
		set(graphics, "guiRenderState", state);
		set(graphics, "scissorStack", cuts.getParameterCount() == 0 ? cuts.newInstance() : cuts.newInstance(new ScreenRectangle(0, 0, 400, 400)));
		return graphics;
	}

	private static void set(GuiGraphicsExtractor graphics, String name, Object value) throws Exception {
		Field field = GuiGraphicsExtractor.class.getDeclaredField(name);
		field.setAccessible(true);
		field.set(graphics, value);
	}

	private static Object read(Class<?> type, String name, Object from) throws Exception {
		Field field = type.getDeclaredField(name);
		field.setAccessible(true);
		return field.get(from);
	}

	/** Paints the pieces into a small picture, {@code scale} dots for each interface pixel, blending as the interface does. */
	private static int[] paint(List<GuiElementRenderState> pieces, int scale) {
		int[] dots = new int[SIDE * scale * SIDE * scale];
		for (GuiElementRenderState piece : pieces) {
			float[] corners = new float[8];
			Matrix3x2fc[] pose = new Matrix3x2fc[1];
			int[] corner = {0};
			piece.buildVertices((VertexConsumer) Proxy.newProxyInstance(PixelMarkVerification.class.getClassLoader(), new Class<?>[]{VertexConsumer.class}, (self, method, args) -> {
				switch (method.getName()) {
					case "addVertexWith2DPose" -> {
						pose[0] = (Matrix3x2fc) args[0];
						corners[corner[0] * 2] = (Float) args[1];
						corners[corner[0] * 2 + 1] = (Float) args[2];
					}
					case "setColor" -> {
						if (++corner[0] == 4) {
							corner[0] = 0;
							quad(dots, scale, pose[0], corners, piece.scissorArea(), (Integer) args[0]);
						}
					}
					default -> throw new AssertionError(method.toString());
				}
				return self;
			}));
			check(corner[0] == 0, "every quad has four corners");
		}
		return dots;
	}

	private static void quad(int[] dots, int scale, Matrix3x2fc pose, float[] at, ScreenRectangle limit, int color) {
		float left = Math.min(at[0], at[4]), right = Math.max(at[0], at[4]), top = Math.min(at[1], at[5]), bottom = Math.max(at[1], at[5]);
		ScreenRectangle near = new ScreenRectangle((int) left, (int) top, (int) (right - left), (int) (bottom - top)).transformMaxBounds(pose);
		Matrix3x2f back = pose.invert(new Matrix3x2f());
		Vector2f dot = new Vector2f();
		int side = SIDE * scale;
		for (int y = Math.max(0, near.top() * scale); y < Math.min(side, near.bottom() * scale); y++) for (int x = Math.max(0, near.left() * scale); x < Math.min(side, near.right() * scale); x++) {
			if (limit != null && (x < limit.left() * scale || x >= limit.right() * scale || y < limit.top() * scale || y >= limit.bottom() * scale)) continue;
			back.transformPosition((x + .5F) / scale, (y + .5F) / scale, dot);
			if (dot.x < left || dot.x >= right || dot.y < top || dot.y >= bottom) continue;
			int under = dots[y * side + x], alpha = color >>> 24, made = 0xFF000000;
			for (int shift = 0; shift < 24; shift += 8) made |= ((color >> shift & 255) * alpha + (under >> shift & 255) * (255 - alpha)) / 255 << shift;
			dots[y * side + x] = made;
		}
	}

	private static void check(boolean right, String what) {
		if (!right) throw new AssertionError(what);
	}
}
