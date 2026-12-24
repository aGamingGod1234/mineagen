package dev.agaminggod.mineagen.client.compat;

import com.mojang.blaze3d.vertex.SectionBufferBuilder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;

/**
 * How the game's section mesher lays out what it makes. Since 26.4 a run holds first one short record a quad, with its block's
 * place in the section, its light and the number of its shape, then the shapes: four corners each, shared by like quads. The
 * record's place reaches one section only, so here every quad gets a shape of its own that says where it lies.
 */
public final class WindowVertices {
	/** The same for every layer. */
	public static final int QUAD = ChunkSectionLayer.SOLID.vertexBufferFaceSize();
	private static final int SHAPE = ChunkSectionLayer.SOLID.vertexBufferBakedFaceSize();
	private static final int CORNER = SHAPE / 4;
	/** Where in a quad's record the number of its shape stands. */
	private static final int NUMBER = 20;

	private WindowVertices() {
	}

	/** A copy of a section's quads with every corner moved. */
	public static byte[] moved(ByteBuffer from, int quads, int x, int y, int z) {
		ByteBuffer in = from.slice().order(ByteOrder.nativeOrder());
		byte[] copy = new byte[quads * (QUAD + SHAPE)];
		ByteBuffer to = ByteBuffer.wrap(copy).order(ByteOrder.nativeOrder());
		in.get(0, copy, 0, quads * QUAD);
		int none = SectionBufferBuilder.packPositionChannel(0F);
		for (int quad = 0; quad < quads; quad++) {
			int record = quad * QUAD, shape = quads * QUAD + quad * SHAPE, place = in.getInt(record);
			in.get(quads * QUAD + in.getInt(record + NUMBER) * SHAPE, copy, shape, SHAPE);
			float dx = SectionBufferBuilder.unpackPositionChannel(place) + x, dy = SectionBufferBuilder.unpackPositionChannel(place >> 8) + y,
					dz = SectionBufferBuilder.unpackPositionChannel(place >> 16) + z;
			for (int at = shape; at < shape + SHAPE; at += CORNER) {
				to.putFloat(at, to.getFloat(at) + dx);
				to.putFloat(at + 4, to.getFloat(at + 4) + dy);
				to.putFloat(at + 8, to.getFloat(at + 8) + dz);
			}
			to.putInt(record, none << 16 | none << 8 | none);
			to.putInt(record + NUMBER, quad);
		}
		return copy;
	}

	/** Several {@link #moved} runs as one. */
	public static byte[] join(List<byte[]> parts) {
		byte[] all = new byte[parts.stream().mapToInt(part -> part.length).sum()];
		ByteBuffer to = ByteBuffer.wrap(all).order(ByteOrder.nativeOrder());
		int shapes = all.length / (QUAD + SHAPE) * QUAD, before = 0;
		for (byte[] part : parts) {
			int quads = part.length / (QUAD + SHAPE);
			System.arraycopy(part, 0, all, before * QUAD, quads * QUAD);
			System.arraycopy(part, quads * QUAD, all, shapes + before * SHAPE, quads * SHAPE);
			for (int quad = before; quad < before + quads; quad++) to.putInt(quad * QUAD + NUMBER, quad);
			before += quads;
		}
		return all;
	}

	/** Where the three floats of a corner's place begin in a run of {@code bytes} bytes. */
	public static int place(int bytes, int quads, int corner) {
		return quads * QUAD + corner * CORNER;
	}
}
