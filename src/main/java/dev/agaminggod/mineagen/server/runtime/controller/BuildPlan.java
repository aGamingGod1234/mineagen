package dev.agaminggod.mineagen.server.runtime.controller;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.server.runtime.DesiredBlockState;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;

/**
 * build structure:"plan" as the body reads it (coordinator/src/build-plan.mjs writes it): one symbol a cell, layers bottom
 * to top, rows north to south, "." for a cell to open and a space for one to leave. Offsets are from the plan's 0,0,0.
 */
public final class BuildPlan {
	static final String SYMBOLS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
	static final int MAX_SIDE = 48;
	static final int MAX_BLOCKS = 4_096;

	/**
	 * One kind of block of the plan. {@code late}: 0 stands by itself, 1 hangs on or stands on the rest, 2 is a torch or the like, which hides what is behind it, 3 is a door.
	 * {@code look}: the way the body must look to turn it as drawn, null when any will do.
	 */
	record Kind(String item, String block, DesiredBlockState desired, int late, Direction partner, Direction look) {
		boolean stands(BlockState state) { return state != null && (desired.matches(state) || soil(state)); }

		/** Drawn dirt grows grass, and grass under a wall turns to dirt. */
		private boolean soil(BlockState state) {
			return block.equals("minecraft:dirt") && state.is(net.minecraft.world.level.block.Blocks.GRASS_BLOCK)
					|| block.equals("minecraft:grass_block") && state.is(net.minecraft.world.level.block.Blocks.DIRT);
		}

		/** Which half of the cell it takes, for stairs, slabs and trapdoors; null when it has none. */
		Boolean top() { return half(desired); }

		/** Whether a click on what lies to {@code side} can give it as drawn: logs lie along the clicked face, a hung lantern needs its ceiling, a ladder its wall. */
		boolean from(Direction side) {
			String axis = desired.properties().get("axis"), hanging = desired.properties().get("hanging"), facing = desired.properties().get("facing");
			if (axis != null) return side.getAxis() == Direction.Axis.byName(axis);
			if (hanging != null) return side == (hanging.equals("true") ? Direction.UP : Direction.DOWN);
			boolean ladder = block.endsWith("ladder");
			Block kind = BuiltInRegistries.BLOCK.getValue(Identifier.tryParse(block));
			// A hopper's spout points at what was clicked, a rod, a shulker box or a crystal away from it.
			if (facing != null && kind instanceof net.minecraft.world.level.block.HopperBlock) return facing.equals("down") ? side.getAxis().isVertical() : side == Direction.byName(facing);
			if (facing != null && byClick(kind)) return side == Direction.byName(facing).getOpposite();
			if (facing != null && (ladder || block.endsWith("_trapdoor")) && (ladder || side.getAxis().isHorizontal())) return side == Direction.byName(facing).getOpposite();
			return true;
		}

		/** Whether the body walks through it: torches, carpets, ladders and gates. */
		boolean passable() {
			Block kind = BuiltInRegistries.BLOCK.getValue(Identifier.tryParse(block));
			return kind instanceof net.minecraft.world.level.block.FenceGateBlock || kind instanceof net.minecraft.world.level.block.LadderBlock || kind instanceof net.minecraft.world.level.block.CarpetBlock
					|| kind.defaultBlockState().getCollisionShape(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty();
		}

		/** A pot, a candle, a head: little enough to stand on furniture, and no fence or wall that joins its neighbours. */
		boolean small() {
			Block kind = BuiltInRegistries.BLOCK.getValue(Identifier.tryParse(block));
			if (kind instanceof net.minecraft.world.level.block.CrossCollisionBlock || kind instanceof net.minecraft.world.level.block.WallBlock) return false;
			var shape = kind.defaultBlockState().getCollisionShape(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
			return !shape.isEmpty() && shape.bounds().getXsize() < 0.8D && shape.bounds().getZsize() < 0.8D;
		}

		/** Whether it falls off or cannot be placed with nothing under it, whatever stands beside it. */
		boolean needsFloor() {
			Block kind = BuiltInRegistries.BLOCK.getValue(Identifier.tryParse(block));
			return kind instanceof DoorBlock || kind instanceof net.minecraft.world.level.block.CarpetBlock || kind instanceof net.minecraft.world.level.block.BasePressurePlateBlock;
		}

		/** Which way the body must look when it clicks what lies to {@code side}, where only that side asks for it. */
		Direction lookAt(Direction side) {
			String facing = desired.properties().get("facing");
			return facing != null && side.getAxis().isVertical() && block.endsWith("_trapdoor") ? Direction.byName(facing).getOpposite() : null;
		}
	}

	/** True for the upper half, false for the lower, null when the drawn state names neither. */
	public static Boolean half(DesiredBlockState desired) {
		String half = desired.properties().getOrDefault("half", desired.properties().get("type"));
		return "top".equals(half) ? Boolean.TRUE : "bottom".equals(half) ? Boolean.FALSE : null;
	}

	/** {@code kind} null: the cell is to be open. */
	record Cell(BlockPos offset, Kind kind) { }

	final List<Cell> cells;
	/** The corners of the plan, both inside it. */
	final BlockPos low, high;
	final int hash;

	private BuildPlan(List<Cell> cells, BlockPos low, BlockPos high, int hash) {
		this.cells = List.copyOf(cells);
		this.low = low;
		this.high = high;
		this.hash = hash;
	}

	static BuildPlan parse(JsonObject arguments) {
		List<Kind> palette = new ArrayList<>();
		for (var entry : arguments.getAsJsonArray("palette")) palette.add(kind(entry.getAsString()));
		if (palette.size() > SYMBOLS.length()) throw invalid("too many kinds of block");
		JsonArray offset = arguments.getAsJsonArray("offset"), layers = arguments.getAsJsonArray("layers");
		int fromX = offset.get(0).getAsInt(), fromZ = offset.get(1).getAsInt(), ground = arguments.get("ground").getAsInt();
		List<Cell> cells = new ArrayList<>();
		int blocks = 0, minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE, minY = Integer.MAX_VALUE;
		int maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE;
		for (int y = 0; y < layers.size(); y++) {
			JsonArray rows = layers.get(y).getAsJsonArray();
			for (int z = 0; z < rows.size(); z++) {
				String row = rows.get(z).getAsString();
				for (int x = 0; x < row.length(); x++) {
					char symbol = row.charAt(x);
					if (symbol == ' ') continue;
					int index = SYMBOLS.indexOf(symbol);
					if (symbol != '.' && (index < 0 || index >= palette.size())) throw invalid("the symbol " + symbol + " names no block of the plan");
					BlockPos at = new BlockPos(fromX + x, y - ground, fromZ + z);
					cells.add(new Cell(at, symbol == '.' ? null : palette.get(index)));
					if (symbol != '.') blocks++;
					minX = Math.min(minX, at.getX()); maxX = Math.max(maxX, at.getX());
					minY = Math.min(minY, at.getY()); maxY = Math.max(maxY, at.getY());
					minZ = Math.min(minZ, at.getZ()); maxZ = Math.max(maxZ, at.getZ());
				}
			}
		}
		if (blocks == 0) throw invalid("the plan has no block to place");
		if (blocks > MAX_BLOCKS || maxX - minX >= MAX_SIDE || maxY - minY >= MAX_SIDE || maxZ - minZ >= MAX_SIDE) throw invalid("the plan is too big for one order");
		int hash = 31 * (31 * arguments.get("palette").toString().hashCode() + layers.toString().hashCode()) + offset.toString().hashCode() + ground;
		return new BuildPlan(cells, new BlockPos(minX, minY, minZ), new BlockPos(maxX, maxY, maxZ), hash);
	}

	/** Blocks of each item the plan is made of. */
	Map<String, Integer> materials() {
		Map<String, Integer> need = new TreeMap<>();
		for (Cell cell : cells) if (cell.kind() != null) need.merge(cell.kind().item(), 1, Integer::sum);
		return need;
	}

	/** A plain block in whatever state it comes. */
	static Kind plain(String item) { return kind(item); }

	private static Kind kind(String text) {
		int open = text.indexOf('[');
		String itemId = open < 0 ? text : text.substring(0, open), properties = open < 0 ? "" : text.substring(open + 1, Math.max(open + 1, text.length() - 1));
		Identifier id = Identifier.tryParse(itemId);
		if (id == null || !BuiltInRegistries.ITEM.containsKey(id) || !(BuiltInRegistries.ITEM.getValue(id) instanceof BlockItem item))
			throw invalid(itemId + " is not an item that can be placed as a block");
		Block block = item.getBlock();
		String blockId = BuiltInRegistries.BLOCK.getKey(block).toString();
		// A stair or slab without its half means the usual one, not whichever half the click gives.
		if (block instanceof StairBlock && !properties.contains("half=")) properties += (properties.isEmpty() ? "" : ",") + "half=bottom";
		if (block instanceof SlabBlock && !properties.contains("type=")) properties += (properties.isEmpty() ? "" : ",") + "type=bottom";
		if (properties.contains("type=double")) throw invalid("a double slab is two blocks in one cell; use the full block");
		if (block instanceof DoorBlock && properties.contains("half=upper")) throw invalid("name a door's lower half only; the upper half comes with it");
		if (block instanceof BedBlock && properties.contains("part=head")) throw invalid("name a bed's foot only; the head comes with it");
		DesiredBlockState desired;
		try {
			desired = DesiredBlockState.parse(properties.isEmpty() ? null : blockId + "[" + properties + "]", blockId);
		} catch (AgentDomainException wrong) {
			throw invalid(wrong.getMessage());
		}
		Direction partner = block instanceof DoorBlock ? Direction.UP
				: block instanceof BedBlock ? Direction.byName(desired.properties().getOrDefault("facing", "north")) : null;
		boolean thin = block.defaultBlockState().getCollisionShape(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty();
		int late = block instanceof DoorBlock ? 3 : thin ? 2 : partner != null || leans(block) ? 1 : 0;
		return new Kind(itemId.contains(":") ? itemId : "minecraft:" + itemId, blockId, desired, late, partner, look(block, desired));
	}

	/** Blocks that point away from the face they are clicked on. */
	private static boolean byClick(Block block) {
		return block instanceof net.minecraft.world.level.block.RodBlock || block instanceof net.minecraft.world.level.block.ShulkerBoxBlock || block instanceof net.minecraft.world.level.block.AmethystClusterBlock;
	}

	/** Stairs, doors, beds, gates and campfires turn the way one looks, furnaces and chests face the one who places them; ladders and torches go by the wall. */
	private static Direction look(Block block, DesiredBlockState desired) {
		String facing = desired.properties().get("facing");
		Direction way = facing == null ? null : Direction.byName(facing);
		if (way == null || way.getAxis().isVertical()) return null;
		if (block instanceof StairBlock || block instanceof DoorBlock || block instanceof BedBlock || block instanceof net.minecraft.world.level.block.FenceGateBlock
				|| block instanceof net.minecraft.world.level.block.CampfireBlock || block instanceof net.minecraft.world.level.block.DecoratedPotBlock || block instanceof net.minecraft.world.level.block.ObserverBlock) return way;
		// An anvil lies across the look.
		if (block instanceof net.minecraft.world.level.block.AnvilBlock) return way.getCounterClockWise();
		if (byClick(block) || block instanceof net.minecraft.world.level.block.HopperBlock) return null;
		if (block instanceof net.minecraft.world.level.block.LadderBlock || block instanceof net.minecraft.world.level.block.TrapDoorBlock || block instanceof net.minecraft.world.level.block.FaceAttachedHorizontalDirectionalBlock
				|| block.defaultBlockState().getCollisionShape(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty()) return null;
		return way.getOpposite();
	}

	/** Whether the block goes in after the walls, floors and roof: it needs one of them, or stands in the way of the work. */
	private static boolean leans(Block block) {
		BlockState state = block.defaultBlockState();
		return state.getCollisionShape(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty() || state.hasBlockEntity()
				|| block instanceof net.minecraft.world.level.block.LanternBlock || block instanceof net.minecraft.world.level.block.TrapDoorBlock
				|| block instanceof net.minecraft.world.level.block.FenceGateBlock || block instanceof net.minecraft.world.level.block.LadderBlock
				|| block instanceof net.minecraft.world.level.block.CarpetBlock || block instanceof net.minecraft.world.level.block.CraftingTableBlock;
	}

	static AgentDomainException invalid(String why) {
		return new AgentDomainException("INVALID_BUILD_PLAN", why);
	}
}
