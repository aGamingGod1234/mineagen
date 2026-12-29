package dev.agaminggod.mineagen.compat;

import dev.agaminggod.mineagen.compat.mixin.FurnaceBurnDurationInvoker;
import dev.agaminggod.mineagen.compat.mixin.LivingEntitySwingStateAccessor;
import dev.agaminggod.mineagen.compat.mixin.SwingStateAccessor;
import java.util.List;
import java.util.stream.Stream;
import net.minecraft.advancements.DisplayInfo;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundOpenSignEditorPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerChatPacket;
import net.minecraft.network.protocol.game.ServerboundSignUpdatePacket;
import net.minecraft.server.network.FilteredText;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Prediction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.attribute.BedRule;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.BundleContents;
import net.minecraft.world.item.crafting.display.SlotDisplay;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignText;
import net.minecraft.world.level.block.entity.SignTextSlot;

/** The Minecraft API calls that differ between 26.x drops; every target under src/compat implements the same ones. */
public final class McCompat {
	public static final String TARGET = "26.3";

	private McCompat() {
	}

	/** The server holds the debug-world flag from 26.4 onwards. */
	public static boolean isDebugWorld(ServerLevel level) {
		return level.isDebug();
	}

	public static void setPermanentlyInvulnerable(Entity entity, boolean invulnerable) {
		entity.setPermanentlyInvulnerable(invulnerable);
	}

	public static boolean velocitySyncPending(Entity entity) {
		return entity.syncVelocity;
	}

	public static final Class<? extends Monster> ENDERMAN = Enderman.class;

	public static boolean isEnderman(Entity entity) {
		return entity instanceof Enderman;
	}

	public static boolean endermanCreepy(Entity entity) {
		return entity instanceof Enderman enderman && enderman.isCreepy();
	}

	public static net.minecraft.world.level.block.state.BlockState endermanCarriedBlock(Entity entity) {
		return entity instanceof Enderman enderman ? enderman.getCarriedBlock() : null;
	}

	/** A mob swing that began this tick or the last (vanilla's swing ticks start at 0 in 26.3). */
	public static boolean swingJustStarted(Mob mob) {
		LivingEntity.SwingState swing = ((LivingEntitySwingStateAccessor) mob).mineagen$swingState();
		return mob.isSwinging() && ((SwingStateAccessor) swing).mineagen$ticks() <= 2;
	}

	/** An attack or dig arm swing: watchers see it, the swinger's own client does not. */
	public static void swingAttack(LivingEntity entity, InteractionHand hand) {
		entity.swing(hand, entity.getItemInHand(hand).getAttackAnimation(), false);
	}

	/** A use arm swing; {@code toSelf} also plays it on the swinger's own client. */
	public static void swingUse(LivingEntity entity, InteractionHand hand, boolean toSelf) {
		entity.swing(hand, entity.getItemInHand(hand).getInteractAnimation(), toSelf);
	}

	public static boolean serverSwing(InteractionResult.Success success) {
		return success.swingSource() == InteractionResult.SwingSource.SERVER_ONLY;
	}

	public static boolean isSlimeOrMagmaCube(Entity entity) {
		return entity instanceof net.minecraft.world.entity.monster.cubemob.AbstractCubeMob cube
				&& (cube instanceof net.minecraft.world.entity.monster.cubemob.Slime || cube instanceof net.minecraft.world.entity.monster.cubemob.MagmaCube);
	}

	public static boolean isMagmaCube(Entity entity) {
		return entity instanceof net.minecraft.world.entity.monster.cubemob.MagmaCube;
	}

	public static boolean cubeIsTiny(Entity entity) {
		return entity instanceof net.minecraft.world.entity.monster.cubemob.AbstractCubeMob cube && cube.isTiny();
	}

	/** A dry, downward pointed-dripstone tip, the only state that drips. */
	public static boolean isDrippingDripstoneTip(net.minecraft.world.level.block.state.BlockState state) {
		return state.is(net.minecraft.world.level.block.Blocks.POINTED_DRIPSTONE)
				&& state.getValue(net.minecraft.world.level.block.SpeleothemBlock.TIP_DIRECTION) == net.minecraft.core.Direction.DOWN
				&& state.getValue(net.minecraft.world.level.block.SpeleothemBlock.THICKNESS) == net.minecraft.world.level.block.state.properties.SpeleothemThickness.TIP
				&& !state.getValue(net.minecraft.world.level.block.SpeleothemBlock.WATERLOGGED);
	}

	public static final net.minecraft.tags.TagKey<net.minecraft.world.level.block.Block> LOGS_THAT_BURN = net.minecraft.tags.BlockItemTags.LOGS_THAT_BURN.block();

	/** Null for a team without a colour. */
	public static net.minecraft.world.scores.DisplaySlot teamDisplaySlot(net.minecraft.world.scores.PlayerTeam team) {
		return team.getColor().map(net.minecraft.world.scores.TeamColor::displaySlot).orElse(null);
	}


	/** Drops like a player's throw; {@code predicted}: the dropper's client already swung, so only watchers see it. */
	public static ItemEntity drop(LivingEntity entity, ItemStack stack, boolean keepOwnership, boolean predicted) {
		return entity.drop(stack, keepOwnership, predicted ? Prediction.PREDICTED : Prediction.SERVER_ONLY);
	}

	public static void dropScattered(LivingEntity entity, ItemStack stack) {
		ItemEntity dropped = entity.createItemStackToDrop(stack, true, false);
		if (dropped != null) entity.level().addFreshEntity(dropped);
	}

	public static void placeItemBackInInventory(Inventory inventory, ItemStack stack) {
		inventory.placeItemBackInInventory(stack, Prediction.SERVER_ONLY);
	}

	public static BundleContents.Mutable mutableBundle(BundleContents contents) {
		return contents.asMutable();
	}

	public static Stream<ItemStack> bundleItemCopies(BundleContents contents) {
		return contents.itemCopies();
	}

	/** Vanilla burn ticks of a fuel, through the furnace's own adjustments when one is given. */
	public static int burnDuration(ServerLevel level, AbstractFurnaceBlockEntity furnace, ItemStack fuel) {
		net.minecraft.world.item.component.CookingFuel component = fuel.get(net.minecraft.core.component.DataComponents.COOKING_FUEL);
		if (component == null) return 0;
		if (furnace instanceof FurnaceBurnDurationInvoker invoker) return invoker.mineagen$burnDuration(level, fuel);
		return component.burnTime() instanceof net.minecraft.world.level.storage.loot.providers.number.ints.ResolvableInt.Constant constant ? constant.value() : 0;
	}

	public static String tagId(SlotDisplay.TagSlotDisplay display) {
		return display.tag().unwrapKey().map(key -> key.location().toString()).orElse("");
	}


	public static boolean bedExplodes(BedRule rule) {
		return rule.destroyOnUse();
	}

	public static Component advancementTitle(DisplayInfo display) {
		return display.title();
	}

	public static boolean advancementShowsToast(DisplayInfo display) {
		return display.showToast();
	}

	public static Component unsignedContent(ClientboundPlayerChatPacket chat) {
		return chat.unsignedContent().orElse(null);
	}


	public static boolean facingFrontText(SignBlockEntity sign, Player player) {
		return sign.getSlotPlayerIsFacing(player) == SignTextSlot.FRONT;
	}

	public static SignText signText(SignBlockEntity sign, boolean front) {
		return sign.getText(front ? SignTextSlot.FRONT : SignTextSlot.BACK);
	}

	public static List<Component> signMessages(SignText text, boolean filtered) {
		return text.getMessages(filtered);
	}

	public static void updateSignText(SignBlockEntity sign, Player player, boolean front, List<FilteredText> lines) {
		sign.updateSignText(player, front ? SignTextSlot.FRONT : SignTextSlot.BACK, lines);
	}

	public static ServerboundSignUpdatePacket signUpdatePacket(BlockPos position, List<String> lines, boolean front) {
		return new ServerboundSignUpdatePacket(position, lines, front ? SignTextSlot.FRONT : SignTextSlot.BACK);
	}

	public static BlockPos signEditorPosition(ClientboundOpenSignEditorPacket packet) {
		return packet.pos();
	}

	public static net.minecraft.core.HolderLookup.Provider datapackWorldRegistries(net.minecraft.server.WorldLoader.DataLoadContext context) {
		return context.datapackWorldRegistries();
	}

	public static net.minecraft.server.dedicated.DedicatedServer launchDedicatedServer(
			java.nio.file.Path serverDir,
			net.minecraft.world.level.storage.LevelStorageSource.LevelStorageAccess storage,
			net.minecraft.server.packs.repository.PackRepository packs,
			net.minecraft.server.WorldStem stem,
			net.minecraft.server.dedicated.DedicatedServerSettings settings
	) {
		net.minecraft.server.Services services = net.minecraft.server.Services.create(
				com.mojang.authlib.services.MinecraftServicesDiscoveryService.create(java.net.Proxy.NO_PROXY),
				serverDir.toFile()
		);
		net.minecraft.server.notifications.NotificationManager notifications = new net.minecraft.server.notifications.NotificationManager();
		net.minecraft.server.jsonrpc.ManagementServer management = net.minecraft.server.jsonrpc.JsonRpc.create(settings, notifications);
		return net.minecraft.server.MinecraftServer.spin(thread -> {
			net.minecraft.server.dedicated.DedicatedServer server = new net.minecraft.server.dedicated.DedicatedServer(
					thread, storage, packs, stem, java.util.Optional.empty(), settings,
					net.minecraft.util.datafix.DataFixers.getDataFixer(), services, management, notifications
			);
			notifications.setServer(server);
			return server;
		});
	}

	/** Still and flowing water are one fluid here, still and flowing lava another. */
	public static boolean sameFluid(net.minecraft.world.level.material.Fluid one, net.minecraft.world.level.material.Fluid other) {
		return one.isSame(other);
	}

	public static boolean falling(net.minecraft.world.level.material.FluidState fluid) {
		return fluid.hasProperty(net.minecraft.world.level.material.FlowingFluid.FALLING) && fluid.getValue(net.minecraft.world.level.material.FlowingFluid.FALLING);
	}

	/** The biome a loaded chunk holds at block coordinates. */
	public static net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> chunkBiome(net.minecraft.world.level.chunk.LevelChunk chunk, int x, int y, int z) {
		return chunk.getNoiseBiome(net.minecraft.core.QuartPos.fromBlock(x), net.minecraft.core.QuartPos.fromBlock(y), net.minecraft.core.QuartPos.fromBlock(z));
	}
}
