package dev.agaminggod.mineagen.compat;

import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import java.util.List;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.ScoreHolderArgument;
import net.minecraft.commands.arguments.SerializableArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.HolderSet;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundOpenSignEditorPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.tags.TagKey;
import net.minecraft.util.context.ContextMap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.crafting.display.SlotDisplay;
import net.minecraft.world.item.crafting.display.SlotDisplayContext;
import net.minecraft.world.level.block.entity.SignTextSlot;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;

/** Minecraft 26.4 fixture builders whose vanilla constructors and factories differ between the 26.x targets. */
public final class TestCompat {
	/** 26.4's sine table rounds to the nearest entry; before, it cut off. */
	public static final boolean ANGLES_ROUND_TO_NEAREST = true;

	private TestCompat() {
	}

	/** Spawn cost filtering only applies to 26.3. */
	public static int verifyTarget() {
		return 0;
	}

	public static Identifier argumentName(ArgumentType<?> argument) {
		return BuiltInRegistries.COMMAND_ARGUMENT_TYPE.getKey(SerializableArgument.unwrapOrThrow(argument).type());
	}

	public static void parseScoreHolder(StringReader reader) throws CommandSyntaxException {
		var context = new net.minecraft.commands.ParseContext.Simple(PermissionSet.ALL_PERMISSIONS,
				net.minecraft.core.RegistryAccess.EMPTY, net.minecraft.world.flag.FeatureFlags.VANILLA_SET,
				net.minecraft.commands.arguments.ValidationWrapper.Provider.IMMEDIATE);
		ScoreHolderArgument.scoreHolder().parse(reader, context);
	}

	public static CommandSourceStack commandSource(CommandSource source, Vec3 position, Vec2 rotation, ServerLevel level, PermissionSet permissions, Component name) {
		return new CommandSourceStack(source, position, rotation, level, permissions, name, null);
	}

	public static HolderLookup.Provider vanillaWorldLookup() {
		return VanillaRegistries.createWorldLookup();
	}

	public static HolderLookup.Provider vanillaDatapackLookup() {
		return VanillaRegistries.createReloadableLookup(VanillaRegistries.createWorldLookup());
	}

	public static ContextMap slotDisplayContext() {
		return ContextMap.builder().buildAndValidate(SlotDisplayContext.CONTEXT);
	}

	@SuppressWarnings("unchecked")
	public static SlotDisplay.TagSlotDisplay unboundTagDisplay(TagKey<Item> key) {
		try {
			var constructor = HolderSet.Named.class.getDeclaredConstructor(net.minecraft.core.HolderOwner.class, TagKey.class);
			constructor.setAccessible(true);
			var named = (HolderSet.Named<Item>) constructor.newInstance(BuiltInRegistries.ITEM, key);
			var bind = HolderSet.Named.class.getDeclaredMethod("bind", List.class);
			bind.setAccessible(true);
			bind.invoke(named, List.of());
			return new SlotDisplay.TagSlotDisplay(named);
		} catch (ReflectiveOperationException exception) {
			throw new AssertionError("could not build an empty item tag", exception);
		}
	}

	public static ClientboundOpenSignEditorPacket openSignEditor(BlockPos position, boolean front) {
		return new ClientboundOpenSignEditorPacket(position, front ? SignTextSlot.FRONT : SignTextSlot.BACK);
	}

	/** 26.3 furnaces burn by the cooking_fuel item component, which the datapack normally supplies. */
	public static void setFuel(DataComponentMap.Builder components, net.minecraft.world.item.Item item, int burnTicks) {
		components.set(DataComponents.COOKING_FUEL, new net.minecraft.world.item.component.CookingFuel(
				new net.minecraft.world.level.storage.loot.providers.number.ints.ResolvableInt.Constant(burnTicks),
				new net.minecraft.world.level.storage.loot.providers.number.floats.ResolvableFloat.Constant(1.0F)));
	}

	/** An unsafely allocated entity has no interpolation handler (aiStep reads it) and, since 26.4, no fluid state (isInWater and isInLava read it). */
	public static void prepareAllocatedEntity(Entity entity) throws ReflectiveOperationException {
		var field = Entity.class.getDeclaredField("interpolationHandler");
		field.setAccessible(true);
		field.set(entity, net.minecraft.world.entity.InterpolationHandler.NO_OP);
		var fluids = Entity.class.getDeclaredField("fluidInteraction");
		fluids.setAccessible(true);
		fluids.set(entity, new net.minecraft.world.entity.EntityFluidInteraction());
	}

	/** 26.4 picks the fluids to jump in from the entity's own trackers, not from isInWater and getFluidHeight. */
	public static void submergeAllocatedEntity(Entity entity, double height) throws ReflectiveOperationException {
		var interaction = Entity.class.getDeclaredField("fluidInteraction");
		interaction.setAccessible(true);
		var tracker = net.minecraft.world.entity.EntityFluidInteraction.class.getDeclaredMethod("getOrCreateTrackerFor", net.minecraft.core.Holder.class);
		tracker.setAccessible(true);
		Object water = tracker.invoke(interaction.get(entity), net.minecraft.world.level.material.Fluids.WATER.builtInRegistryHolder());
		var depth = water.getClass().getDeclaredField("height");
		depth.setAccessible(true);
		depth.setDouble(water, height);
	}

	public static net.minecraft.world.level.block.state.BlockState dripstone(boolean tip) {
		return net.minecraft.world.level.block.Blocks.POINTED_DRIPSTONE.defaultBlockState()
				.setValue(net.minecraft.world.level.block.PointedDripstoneBlock.TIP_DIRECTION, net.minecraft.core.Direction.DOWN)
				.setValue(net.minecraft.world.level.block.PointedDripstoneBlock.THICKNESS, tip
						? net.minecraft.world.level.block.state.properties.SpeleothemThickness.TIP
						: net.minecraft.world.level.block.state.properties.SpeleothemThickness.BASE);
	}

	/** The HUD locator bar class (LocatorBarRenderer before 26.2). */
	public static final String LOCATOR_BAR_CLASS = "net.minecraft.client.gui.contextualbar.LocatorBar";

	/** Flowing water that is {@code amount} eighths high, or falls. */
	public static net.minecraft.world.level.material.FluidState flowingWater(int amount, boolean falling) {
		return net.minecraft.world.level.material.Fluids.WATER.getFlowing(falling ? 8 : amount);
	}

	/** Every command a dedicated server registers; since 26.4 they no longer ask for the registries. */
	public static com.mojang.brigadier.CommandDispatcher<net.minecraft.commands.CommandSourceStack> vanillaCommands(HolderLookup.Provider lookup) {
		com.mojang.brigadier.CommandDispatcher<net.minecraft.commands.CommandSourceStack> dispatcher = new com.mojang.brigadier.CommandDispatcher<>();
		net.minecraft.commands.Commands.registerVanillaCommands(dispatcher, net.minecraft.commands.Commands.CommandSelection.DEDICATED,
				net.minecraft.commands.CommandBuildContext.simple(net.minecraft.world.flag.FeatureFlags.VANILLA_SET));
		return dispatcher;
	}

	/** Reads a command as the server console would, without running it. 26.4 reads with a converted copy of the tree and keeps the result to itself. */
	public static java.util.function.Function<String, com.mojang.brigadier.ParseResults<?>> commandParser(
			com.mojang.brigadier.CommandDispatcher<CommandSourceStack> commands, HolderLookup.Provider lookup) {
		var box = net.minecraft.commands.ParseBox.fromFullTree(commands);
		var console = new net.minecraft.commands.ParseContext.Simple(PermissionSet.ALL_PERMISSIONS, lookup, net.minecraft.world.flag.FeatureFlags.VANILLA_SET,
				net.minecraft.commands.arguments.ValidationWrapper.Provider.IMMEDIATE);
		return command -> {
			try {
				var results = net.minecraft.commands.ParseBox.Result.class.getDeclaredField("parseResults");
				results.setAccessible(true);
				return (com.mojang.brigadier.ParseResults<?>) results.get(box.parse(command, console));
			} catch (ReflectiveOperationException failure) {
				throw new AssertionError("the parsed command could not be read", failure);
			}
		};
	}
}
