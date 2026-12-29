package dev.agaminggod.mineagen.client.gui.ground;

import dev.agaminggod.mineagen.client.compat.McClientCompat;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.Lightmap;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.BlockDestructionProgress;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.decoration.HangingEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BeaconBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * What stands on the window's ground this frame, in the game's own models, poses and light: the bot, what
 * {@link GroundSight} says it sees, the chests, beds and signs that show, and the cracks in the block the bot mines.
 * Client thread only; one instance per window.
 */
final class RealGroundLife {
	/** The land beside the bot is drawn this far, to the outer edge of its last block; a mob past it would hang in the air. */
	private static final float FAR = GroundBuilder.SPAN + .5F;
	/** The game's shadow of something five blocks from the eye. */
	private static final float SHADOW = .9F;
	/** Shadows lie this far above their block: seen without perspective, one at the same height comes out striped. */
	private static final float LIFT = .01F;
	private static final Logger LOGGER = LoggerFactory.getLogger(RealGroundLife.class);

	/** {@code cracked} is null while the bot mines nothing that shows; {@code crack} runs from 0 to 9. */
	record Life(List<EntityRenderState> bodies, List<BlockEntityRenderState> chests, BlockPos cracked, int crack) {
	}

	private final GroundSight sight = new GroundSight();
	private boolean warned;

	/** {@code cells} and {@code things} belong to the picture on the screen; {@code things} are its cells where {@link GroundSight#thing} holds, {@code far} its land far below or null. */
	Life life(LivingEntity bot, GroundCells cells, GroundFar far, List<BlockPos> things, GroundCamera camera, float partial) {
		List<EntityRenderState> bodies = new ArrayList<>();
		body(bodies, bot, cells.level, partial);
		for (Entity entity : sight.seen(bot, cells, far)) {
			Direction front = entity instanceof HangingEntity ? entity.getDirection() : null;
			boolean below = far != null && front == null && far.holds(entity.getX() - cells.x, entity.getY() - cells.y, entity.getZ() - cells.z);
			// The dragon flies: it shows by its wing or tail with its middle past the land.
			if (below || entity instanceof EnderDragon || shows(camera, (float) (entity.getX() - cells.x - .5), (float) (entity.getZ() - cells.z - .5), front)) body(bodies, entity, cells.level, partial);
		}
		List<BlockEntityRenderState> chests = new ArrayList<>();
		for (BlockPos pos : things) chest(chests, cells.level.getBlockEntity(pos), partial);
		BlockDestructionProgress mined = mined(bot, cells);
		return new Life(bodies, chests, mined == null ? null : mined.getPos(), mined == null ? 0 : Math.clamp(mined.getProgress(), 0, 9));
	}

	/** Lets go of the world. */
	void forget() {
		sight.forget();
	}

	/** Over land that is drawn, and a frame or painting only from its front: its wall may be cut away, and nobody sees its back. */
	static boolean shows(GroundCamera camera, float x, float z, Direction front) {
		if (Math.abs(x) > FAR || Math.abs(z) > FAR) return false;
		return front == null || front.getAxis().isVertical() || camera.a(front.getStepX(), front.getStepZ()) + camera.b(front.getStepX(), front.getStepZ()) > 0;
	}

	private void body(List<EntityRenderState> bodies, Entity entity, Level level, float partial) {
		try {
			EntityRenderer<? super Entity, ?> renderer = Minecraft.getInstance().getEntityRenderDispatcher().getRenderer(entity);
			if (renderer == null) return;
			EntityRenderState state = renderer.createRenderState(entity, partial);
			state.outlineColor = 0;
			state.nameTag = null;
			state.scoreText = null;
			// Whom only the player's own team could make out stays unseen here.
			if (state instanceof LivingEntityRenderState living && living.isInvisible) living.isInvisibleToPlayer = true;
			shadow(state, level);
			bodies.add(state);
		} catch (RuntimeException error) {
			warn(entity, error);
		}
	}

	/** By the block entity's own renderer: the game's dispatcher goes by how far the player's camera is. */
	private <E extends BlockEntity, S extends BlockEntityRenderState> void chest(List<BlockEntityRenderState> chests, E block, float partial) {
		// A beacon's beam runs to the top of the world, far out of the window.
		if (block == null || block instanceof BeaconBlockEntity || !block.getType().isValid(block.getBlockState())) return;
		try {
			BlockEntityRenderer<E, S> renderer = Minecraft.getInstance().getBlockEntityRenderDispatcher().getRenderer(block);
			if (renderer == null) return;
			S state = renderer.createRenderState();
			renderer.extractRenderState(block, state, partial, Vec3.atCenterOf(block.getBlockPos()), null);
			chests.add(state);
		} catch (RuntimeException error) {
			warn(block, error);
		}
	}

	/** Only the bot's own digging: another player's cracks could be behind a wall. */
	private static BlockDestructionProgress mined(LivingEntity bot, GroundCells cells) {
		for (var progresses : McClientCompat.destructionProgress(cells.level).values()) for (BlockDestructionProgress progress : progresses) {
			if (progress.getId() == bot.getId() && progress.getPos().closerThan(bot.blockPosition(), 8)) return progress;
		}
		return null;
	}

	private void warn(Object thing, RuntimeException error) {
		if (!warned) LOGGER.warn("The control center's window leaves out {}, which could not be drawn", thing, error);
		warned = true;
	}

	/** The game's own round shadow; it fades it by the distance to the player's camera, which says nothing here. */
	private static void shadow(EntityRenderState state, Level level) {
		state.shadowPieces.clear();
		float radius = state.shadowRadius;
		if (radius <= 0F || state.isInvisible) return;
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		for (int z = Mth.floor(state.z - radius); z <= Mth.floor(state.z + radius); z++) for (int x = Mth.floor(state.x - radius); x <= Mth.floor(state.x + radius); x++) {
			for (int y = Mth.floor(state.y - Math.min(SHADOW * 2F - 1F, radius)); y <= Mth.floor(state.y); y++) {
				pos.set(x, y - 1, z);
				BlockState below = level.getBlockState(pos);
				if (below.getRenderShape() == RenderShape.INVISIBLE || !below.isCollisionShapeFullBlock(level, pos)) continue;
				var shape = below.getShape(level, pos);
				pos.setY(y);
				int brightness = level.getMaxLocalRawBrightness(pos);
				if (shape.isEmpty() || brightness <= 3) continue;
				float alpha = Math.clamp((SHADOW - (float) (state.y - y) * .5F) * .5F * Lightmap.getBrightness(level.dimensionType(), brightness), 0F, 1F);
				state.shadowPieces.add(new EntityRenderState.ShadowPiece((float) (x - state.x), (float) (y - state.y) + LIFT, (float) (z - state.z), shape, alpha));
			}
		}
	}
}
