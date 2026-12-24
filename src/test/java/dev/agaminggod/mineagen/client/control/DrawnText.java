package dev.agaminggod.mineagen.client.control;

import java.awt.*;
import java.awt.font.FontRenderContext;
import java.awt.font.GlyphVector;
import java.awt.geom.AffineTransform;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.awt.image.BufferedImageOp;
import java.awt.image.ImageObserver;
import java.awt.image.RenderedImage;
import java.awt.image.renderable.RenderableImage;
import java.nio.charset.Charset;
import java.text.AttributedCharacterIterator;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Paper that also notes down which words were drawn on it, where and in which colour, as somebody looking at it reads them. */
final class DrawnText extends Graphics2D {
	/** One piece of text: its colour, its place in screen pixels, and the part of that place which is not cut off. */
	record Text(String words, Color color, Rectangle2D place, Rectangle2D seen) {
		boolean whole() {
			return seen.contains(place);
		}

		boolean over(Text other) {
			return seen.intersects(other.seen);
		}
	}

	private static final int GLYPH = 8;
	private static final Charset GAME_FONT = Charset.forName("IBM437");
	private final Graphics2D paper;
	private final Notes notes;

	private static final class Notes {
		private final int width, height;
		private final List<Text> texts = new ArrayList<>();
		private final Map<Image, Color> inks = new IdentityHashMap<>();
		private StringBuilder words;
		private Color ink;
		private int left, next, top, scale;
		private AffineTransform where;
		private Rectangle2D open;

		private Notes(int width, int height) {
			this.width = width;
			this.height = height;
		}
	}

	DrawnText(int width, int height) {
		// Nobody looks at the colours of the paper itself, and one dot of it takes far less time to draw on.
		this(new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB).createGraphics(), new Notes(width, height));
	}

	private DrawnText(Graphics2D paper, Notes notes) {
		this.paper = paper;
		this.notes = notes;
	}

	/** Everything written, without the shadow under each piece. */
	List<Text> texts() {
		finish();
		List<Text> read = new ArrayList<>();
		for (int index = 0; index < notes.texts.size(); index++) {
			Text text = notes.texts.get(index);
			Text after = index + 1 < notes.texts.size() ? notes.texts.get(index + 1) : null;
			boolean shadow = after != null && after.words.equals(text.words) && after.place.getX() < text.place.getX() && after.place.getY() < text.place.getY()
					&& text.place.getX() - after.place.getX() < after.place.getHeight();
			if (!shadow) read.add(text);
		}
		return read;
	}

	/** One letter of the game's font: letters side by side make a piece of text. */
	private void letter(Image atlas, int x, int y, int size, int code) {
		Color ink = notes.inks.computeIfAbsent(atlas, DrawnText::ink);
		int scale = size / GLYPH;
		char letter = code < 128 ? (char) code : new String(new byte[] { (byte) code }, GAME_FONT).charAt(0);
		int gap = x - notes.next;
		boolean goesOn = notes.words != null && ink.equals(notes.ink) && y == notes.top && scale == notes.scale
				&& paper.getTransform().equals(notes.where) && gap >= 0 && gap % (4 * scale) == 0 && gap <= 16 * scale;
		if (goesOn) {
			notes.words.append(" ".repeat(gap / (4 * scale)));
		} else {
			finish();
			notes.words = new StringBuilder();
			notes.ink = ink;
			notes.left = x;
			notes.top = y;
			notes.scale = scale;
			notes.where = paper.getTransform();
			notes.open = open();
		}
		notes.words.append(letter);
		notes.next = x + (McUi.width(String.valueOf(letter)) + 1) * scale;
	}

	private void finish() {
		if (notes.words == null) return;
		note(notes.words.toString(), notes.ink, new Rectangle(notes.left, notes.top, notes.next - notes.left - notes.scale, GLYPH * notes.scale), notes.where, notes.open);
		notes.words = null;
	}

	private void note(String words, Color ink, Rectangle place, AffineTransform where, Rectangle2D open) {
		Rectangle2D on = where.createTransformedShape(place).getBounds2D();
		notes.texts.add(new Text(words, ink, on, on.createIntersection(open)));
	}

	/** The part of the paper that can be drawn on now. */
	private Rectangle2D open() {
		Rectangle2D sheet = new Rectangle(0, 0, notes.width, notes.height);
		Shape clip = paper.getClip();
		return clip == null ? sheet : sheet.createIntersection(paper.getTransform().createTransformedShape(clip).getBounds2D());
	}

	private static Color ink(Image atlas) {
		BufferedImage image = (BufferedImage) atlas;
		for (int y = 0; y < image.getHeight(); y++) {
			for (int x = 0; x < image.getWidth(); x++) if (image.getRGB(x, y) >>> 24 > 0) return new Color(image.getRGB(x, y) & 0xFFFFFF);
		}
		return Color.BLACK;
	}

	@Override public boolean drawImage(Image image, int x1, int y1, int x2, int y2, int sx1, int sy1, int sx2, int sy2, ImageObserver observer) {
		int cell = image.getWidth(null) / 16;
		if (sx2 - sx1 == cell && sy2 - sy1 == cell) letter(image, x1, y1, x2 - x1, sy1 / cell * 16 + sx1 / cell);
		return paper.drawImage(image, x1, y1, x2, y2, sx1, sy1, sx2, sy2, observer);
	}

	/** Without the game's own font at hand every letter counts as six wide. */
	@Override public void drawString(String words, int x, int y) {
		finish();
		int scale = paper.getFont().getSize() / GLYPH;
		note(words, new Color(getColor().getRGB() & 0xFFFFFF), new Rectangle(x, y - 7 * scale, McUi.width(words) * scale, GLYPH * scale), paper.getTransform(), open());
		paper.drawString(words, x, y);
	}

	@Override public Graphics create() { return new DrawnText((Graphics2D) paper.create(), notes); }
	@Override public void drawString(String words, float x, float y) { drawString(words, Math.round(x), Math.round(y)); }
	@Override public void dispose() { paper.dispose(); }

	// The rest goes straight to the paper.
	@Override public void draw(Shape shape) { paper.draw(shape); }
	@Override public boolean drawImage(Image image, AffineTransform form, ImageObserver observer) { return paper.drawImage(image, form, observer); }
	@Override public void drawImage(BufferedImage image, BufferedImageOp op, int x, int y) { paper.drawImage(image, op, x, y); }
	@Override public void drawRenderedImage(RenderedImage image, AffineTransform form) { paper.drawRenderedImage(image, form); }
	@Override public void drawRenderableImage(RenderableImage image, AffineTransform form) { paper.drawRenderableImage(image, form); }
	@Override public void drawString(AttributedCharacterIterator text, int x, int y) { paper.drawString(text, x, y); }
	@Override public void drawString(AttributedCharacterIterator text, float x, float y) { paper.drawString(text, x, y); }
	@Override public void drawGlyphVector(GlyphVector glyphs, float x, float y) { paper.drawGlyphVector(glyphs, x, y); }
	@Override public void fill(Shape shape) { paper.fill(shape); }
	@Override public boolean hit(Rectangle rectangle, Shape shape, boolean stroke) { return paper.hit(rectangle, shape, stroke); }
	@Override public GraphicsConfiguration getDeviceConfiguration() { return paper.getDeviceConfiguration(); }
	@Override public void setComposite(Composite composite) { paper.setComposite(composite); }
	@Override public void setPaint(Paint paint) { paper.setPaint(paint); }
	@Override public void setStroke(Stroke stroke) { paper.setStroke(stroke); }
	@Override public void setRenderingHint(RenderingHints.Key key, Object value) { paper.setRenderingHint(key, value); }
	@Override public Object getRenderingHint(RenderingHints.Key key) { return paper.getRenderingHint(key); }
	@Override public void setRenderingHints(Map<?, ?> hints) { paper.setRenderingHints(hints); }
	@Override public void addRenderingHints(Map<?, ?> hints) { paper.addRenderingHints(hints); }
	@Override public RenderingHints getRenderingHints() { return paper.getRenderingHints(); }
	@Override public void translate(int x, int y) { paper.translate(x, y); }
	@Override public void translate(double x, double y) { paper.translate(x, y); }
	@Override public void rotate(double angle) { paper.rotate(angle); }
	@Override public void rotate(double angle, double x, double y) { paper.rotate(angle, x, y); }
	@Override public void scale(double x, double y) { paper.scale(x, y); }
	@Override public void shear(double x, double y) { paper.shear(x, y); }
	@Override public void transform(AffineTransform form) { paper.transform(form); }
	@Override public void setTransform(AffineTransform form) { paper.setTransform(form); }
	@Override public AffineTransform getTransform() { return paper.getTransform(); }
	@Override public Paint getPaint() { return paper.getPaint(); }
	@Override public Composite getComposite() { return paper.getComposite(); }
	@Override public void setBackground(Color color) { paper.setBackground(color); }
	@Override public Color getBackground() { return paper.getBackground(); }
	@Override public Stroke getStroke() { return paper.getStroke(); }
	@Override public void clip(Shape shape) { paper.clip(shape); }
	@Override public FontRenderContext getFontRenderContext() { return paper.getFontRenderContext(); }
	@Override public Color getColor() { return paper.getColor(); }
	@Override public void setColor(Color color) { paper.setColor(color); }
	@Override public void setPaintMode() { paper.setPaintMode(); }
	@Override public void setXORMode(Color color) { paper.setXORMode(color); }
	@Override public Font getFont() { return paper.getFont(); }
	@Override public void setFont(Font font) { paper.setFont(font); }
	@Override public FontMetrics getFontMetrics(Font font) { return paper.getFontMetrics(font); }
	@Override public Rectangle getClipBounds() { return paper.getClipBounds(); }
	@Override public void clipRect(int x, int y, int width, int height) { paper.clipRect(x, y, width, height); }
	@Override public void setClip(int x, int y, int width, int height) { paper.setClip(x, y, width, height); }
	@Override public Shape getClip() { return paper.getClip(); }
	@Override public void setClip(Shape shape) { paper.setClip(shape); }
	@Override public void copyArea(int x, int y, int width, int height, int dx, int dy) { paper.copyArea(x, y, width, height, dx, dy); }
	@Override public void drawLine(int x1, int y1, int x2, int y2) { paper.drawLine(x1, y1, x2, y2); }
	@Override public void fillRect(int x, int y, int width, int height) { paper.fillRect(x, y, width, height); }
	@Override public void clearRect(int x, int y, int width, int height) { paper.clearRect(x, y, width, height); }
	@Override public void drawRoundRect(int x, int y, int width, int height, int arcWidth, int arcHeight) { paper.drawRoundRect(x, y, width, height, arcWidth, arcHeight); }
	@Override public void fillRoundRect(int x, int y, int width, int height, int arcWidth, int arcHeight) { paper.fillRoundRect(x, y, width, height, arcWidth, arcHeight); }
	@Override public void drawOval(int x, int y, int width, int height) { paper.drawOval(x, y, width, height); }
	@Override public void fillOval(int x, int y, int width, int height) { paper.fillOval(x, y, width, height); }
	@Override public void drawArc(int x, int y, int width, int height, int start, int angle) { paper.drawArc(x, y, width, height, start, angle); }
	@Override public void fillArc(int x, int y, int width, int height, int start, int angle) { paper.fillArc(x, y, width, height, start, angle); }
	@Override public void drawPolyline(int[] xs, int[] ys, int count) { paper.drawPolyline(xs, ys, count); }
	@Override public void drawPolygon(int[] xs, int[] ys, int count) { paper.drawPolygon(xs, ys, count); }
	@Override public void fillPolygon(int[] xs, int[] ys, int count) { paper.fillPolygon(xs, ys, count); }
	@Override public boolean drawImage(Image image, int x, int y, ImageObserver observer) { return paper.drawImage(image, x, y, observer); }
	@Override public boolean drawImage(Image image, int x, int y, int width, int height, ImageObserver observer) { return paper.drawImage(image, x, y, width, height, observer); }
	@Override public boolean drawImage(Image image, int x, int y, Color color, ImageObserver observer) { return paper.drawImage(image, x, y, color, observer); }
	@Override public boolean drawImage(Image image, int x, int y, int width, int height, Color color, ImageObserver observer) { return paper.drawImage(image, x, y, width, height, color, observer); }
	@Override public boolean drawImage(Image image, int x1, int y1, int x2, int y2, int sx1, int sy1, int sx2, int sy2, Color color, ImageObserver observer) { return paper.drawImage(image, x1, y1, x2, y2, sx1, sy1, sx2, sy2, color, observer); }
}
