package dev.agaminggod.mineagen.client.gui.ground;

import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexSorting;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.renderer.SectionBufferBuilderPack;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import org.joml.Matrix4f;

/**
 * The window's ground as the game's own section mesher makes it: one run of quads per layer, counted from {@link #origin}
 * in blocks. Built on a worker. The window looks along one fixed line, so see-through quads are put in order once.
 */
public final class RealGroundMesh {
	/** The bytes of one vertex begin with its place, three floats. */
	private static final int PLACE = 3 * Float.BYTES;

	/** {@code order} is null where any order will do. */
	public record Layer(byte[] vertices, int quads, int[] order) {
	}

	public final BlockPos origin;
	public final Map<ChunkSectionLayer, Layer> layers = new EnumMap<>(ChunkSectionLayer.class);
	final RealGroundBlocks blocks;

	RealGroundMesh(RealGroundBlocks blocks, GroundCamera camera, SectionCompiler compiler) {
		GroundCells cells = blocks.cells;
		origin = new BlockPos(cells.x, cells.y, cells.z);
		this.blocks = blocks;
		RealGroundRegion region = new RealGroundRegion(cells.level, blocks);
		Map<ChunkSectionLayer, List<byte[]>> parts = new EnumMap<>(ChunkSectionLayer.class);
		Map<ChunkSectionLayer, Integer> vertices = new EnumMap<>(ChunkSectionLayer.class);
		try (SectionBufferBuilderPack pack = new SectionBufferBuilderPack()) {
			for (int sy = cells.y + RealGroundBlocks.LOW >> 4; sy <= cells.y + RealGroundBlocks.HIGH >> 4; sy++) {
				for (int sz = cells.z - RealGroundBlocks.REACH >> 4; sz <= cells.z + RealGroundBlocks.REACH >> 4; sz++) {
					for (int sx = cells.x - RealGroundBlocks.REACH >> 4; sx <= cells.x + RealGroundBlocks.REACH >> 4; sx++) {
						if (blocks.empty(sx, sy, sz)) continue;
						SectionCompiler.Results made = compiler.compile(SectionPos.of(sx, sy, sz), region, VertexSorting.DISTANCE_TO_ORIGIN, pack);
						for (Map.Entry<ChunkSectionLayer, MeshData> part : made.renderedLayers.entrySet()) {
							int count = part.getValue().drawState().vertexCount();
							parts.computeIfAbsent(part.getKey(), any -> new ArrayList<>())
									.add(moved(part.getValue().vertexBuffer(), count, (sx << 4) - cells.x, (sy << 4) - cells.y, (sz << 4) - cells.z));
							vertices.merge(part.getKey(), count, Integer::sum);
						}
						made.release();
						pack.clearAll();
					}
				}
			}
		}
		Matrix4f view = view(camera);
		parts.forEach((layer, list) -> {
			byte[] all = join(list);
			int quads = vertices.get(layer) / 4;
			layers.put(layer, new Layer(all, quads, layer == ChunkSectionLayer.TRANSLUCENT ? farToNear(all, quads, view) : null));
		});
	}

	/** A copy of the section's vertices, counted from the picture's origin instead of the section's corner. */
	private static byte[] moved(ByteBuffer from, int count, int x, int y, int z) {
		byte[] copy = new byte[from.remaining()];
		from.duplicate().get(copy);
		ByteBuffer to = ByteBuffer.wrap(copy).order(ByteOrder.nativeOrder());
		int size = copy.length / count;
		for (int at = 0; at + PLACE <= copy.length; at += size) {
			to.putFloat(at, to.getFloat(at) + x);
			to.putFloat(at + 4, to.getFloat(at + 4) + y);
			to.putFloat(at + 8, to.getFloat(at + 8) + z);
		}
		return copy;
	}

	private static byte[] join(List<byte[]> parts) {
		byte[] all = new byte[parts.stream().mapToInt(part -> part.length).sum()];
		int at = 0;
		for (byte[] part : parts) {
			System.arraycopy(part, 0, all, at, part.length);
			at += part.length;
		}
		return all;
	}

	private static int[] farToNear(byte[] vertices, int quads, Matrix4f view) {
		ByteBuffer from = ByteBuffer.wrap(vertices).order(ByteOrder.nativeOrder());
		int size = vertices.length / (quads * 4);
		// The nearness as sortable bits above, the quad's number below.
		long[] keys = new long[quads];
		for (int quad = 0; quad < quads; quad++) {
			float near = 0;
			for (int corner = 0; corner < 4; corner++) {
				int at = (quad * 4 + corner) * size;
				near += view.m02() * from.getFloat(at) + view.m12() * from.getFloat(at + 4) + view.m22() * from.getFloat(at + 8);
			}
			keys[quad] = (long) Math.round(near * 1_000) << 32 | quad;
		}
		java.util.Arrays.sort(keys);
		int[] order = new int[quads * 6];
		for (int i = 0; i < quads; i++) {
			int first = (int) keys[i] * 4, at = i * 6;
			order[at] = first;
			order[at + 1] = first + 1;
			order[at + 2] = first + 2;
			order[at + 3] = first + 2;
			order[at + 4] = first + 3;
			order[at + 5] = first;
		}
		return order;
	}

	/** From the world to the window's corner: right, up and towards the viewer. */
	static Matrix4f view(GroundCamera corner) {
		float rx = (corner.ax - corner.bx) * GroundCamera.ACROSS, rz = (corner.az - corner.bz) * GroundCamera.ACROSS;
		float ux = -(corner.ax + corner.bx) * GroundCamera.DOWN, uy = GroundCamera.UP, uz = -(corner.az + corner.bz) * GroundCamera.DOWN;
		// Right crossed with up; right is level, so its height falls away.
		float bx = -rz * uy, by = rz * ux - rx * uz, bz = rx * uy;
		return new Matrix4f(rx, ux, bx, 0, 0, uy, by, 0, rz, uz, bz, 0, 0, 0, 0, 1);
	}
}
