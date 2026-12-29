package dev.agaminggod.mineagen.client.compat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

/** How the game's section mesher lays out what it makes: before 26.4 four whole corners a quad, each beginning with its place. */
public final class WindowVertices {
	/** The bytes of one corner begin with its place, three floats. */
	private static final int PLACE = 3 * Float.BYTES;

	private WindowVertices() {
	}

	/** A copy of a section's quads with every corner moved. */
	public static byte[] moved(ByteBuffer from, int quads, int x, int y, int z) {
		byte[] copy = new byte[from.remaining()];
		from.duplicate().get(copy);
		ByteBuffer to = ByteBuffer.wrap(copy).order(ByteOrder.nativeOrder());
		int size = copy.length / (quads * 4);
		for (int at = 0; at + PLACE <= copy.length; at += size) {
			to.putFloat(at, to.getFloat(at) + x);
			to.putFloat(at + 4, to.getFloat(at + 4) + y);
			to.putFloat(at + 8, to.getFloat(at + 8) + z);
		}
		return copy;
	}

	/** Several {@link #moved} runs as one. */
	public static byte[] join(List<byte[]> parts) {
		byte[] all = new byte[parts.stream().mapToInt(part -> part.length).sum()];
		int at = 0;
		for (byte[] part : parts) {
			System.arraycopy(part, 0, all, at, part.length);
			at += part.length;
		}
		return all;
	}

	/** Where the three floats of a corner's place begin in a run of {@code bytes} bytes. */
	public static int place(int bytes, int quads, int corner) {
		return corner * (bytes / (quads * 4));
	}
}
