package dev.agaminggod.mineagen.server.runtime.controller;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.agaminggod.mineagen.agent.AgentDomainException;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Half;

/** build structure:"plan" as the body reads the order: which cell gets what, and what counts as standing. */
public final class PlanOrderVerification {
	private static int checks;

	public static int verify() {
		checks = 0;
		BuildPlan plan = BuildPlan.parse(order(
				"['minecraft:cobblestone','minecraft:oak_door[facing=north]','minecraft:oak_stairs[facing=east]','minecraft:torch','minecraft:red_bed[facing=west]']",
				"[['AAA','A A'],['.BA','D E'],['','  C']]", 1, "[-1,4]"));
		Map<BlockPos, BuildPlan.Kind> cells = new java.util.HashMap<>();
		for (BuildPlan.Cell cell : plan.cells) cells.put(cell.offset(), cell.kind());
		check(plan.cells.size() == 11, "a space leaves the cell out, a dot keeps it");
		check(cells.containsKey(new BlockPos(-1, 0, 4)) && cells.get(new BlockPos(-1, 0, 4)) == null, "a dot is a cell to open");
		check(!cells.containsKey(new BlockPos(0, -1, 5)), "a space says nothing about the cell");
		check(plan.low.equals(new BlockPos(-1, -1, 4)) && plan.high.equals(new BlockPos(1, 1, 5)), "the layer named ground is y 0: " + plan.low + " " + plan.high);
		check(plan.materials().equals(Map.of("minecraft:cobblestone", 6, "minecraft:oak_door", 1, "minecraft:oak_stairs", 1, "minecraft:torch", 1, "minecraft:red_bed", 1)), "materials " + plan.materials());

		BuildPlan.Kind door = cells.get(new BlockPos(0, 0, 4)), stair = cells.get(new BlockPos(1, 1, 5)), torch = cells.get(new BlockPos(-1, 0, 5)), bed = cells.get(new BlockPos(1, 0, 5));
		check(door.late() > torch.late() && door.partner() == Direction.UP, "a door goes in last and brings its upper half");
		check(stair.late() == 0 && bed.late() > stair.late() && torch.late() > bed.late(), "what leans on the rest comes after it, torches after the furniture");
		check(stair.look() == Direction.EAST && door.look() == Direction.NORTH && torch.look() == null, "stairs and doors turn the way one looks");
		check(bed.partner() == Direction.WEST, "a bed's head lies the way it faces");
		BlockState east = Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.FACING, Direction.EAST);
		check(stair.stands(east) && !stair.stands(east.setValue(StairBlock.HALF, Half.TOP)) && !stair.stands(east.setValue(StairBlock.FACING, Direction.WEST)), "a stair without a half is the usual one, turned as drawn");
		check(stair.top() == Boolean.FALSE && torch.top() == null && door.top() == null, "stairs and slabs take the lower half unless drawn otherwise");
		List<BuildPlan.Cell> halves = BuildPlan.parse(order("['minecraft:oak_slab[type=top]','minecraft:dirt','minecraft:grass_block','minecraft:stone']", "[['ABCD']]", 0, "[0,0]")).cells;
		check(halves.get(0).kind().top() == Boolean.TRUE, "an upper slab is clicked high");
		check(halves.get(1).kind().stands(Blocks.GRASS_BLOCK.defaultBlockState()) && halves.get(2).kind().stands(Blocks.DIRT.defaultBlockState())
				&& !halves.get(3).kind().stands(Blocks.DIRT.defaultBlockState()), "grass grows on drawn dirt and goes under a wall");
		check(torch.stands(Blocks.TORCH.defaultBlockState()) && torch.stands(Blocks.WALL_TORCH.defaultBlockState()), "a torch stands on the floor or on a wall");

		check(plan.hash == BuildPlan.parse(order("['minecraft:cobblestone','minecraft:oak_door[facing=north]','minecraft:oak_stairs[facing=east]','minecraft:torch','minecraft:red_bed[facing=west]']",
				"[['AAA','A A'],['.BA','D E'],['','  C']]", 1, "[-1,4]")).hash, "the same order goes on with the same plan");
		for (String[] wrong : List.of(new String[] { "['minecraft:water']", "[['A']]" }, new String[] { "['minecraft:stick']", "[['A']]" }, new String[] { "['minecraft:oak_slab[type=double]']", "[['A']]" },
				new String[] { "['minecraft:oak_door[half=upper]']", "[['A']]" }, new String[] { "['minecraft:oak_stairs[facing=up]']", "[['A']]" }, new String[] { "['minecraft:stone']", "[['B']]" }, new String[] { "['minecraft:stone']", "[['.']]" })) {
			String code = null;
			try { BuildPlan.parse(order(wrong[0], wrong[1], 0, "[0,0]")); } catch (AgentDomainException refused) { code = refused.code(); }
			check("INVALID_BUILD_PLAN".equals(code), wrong[0] + wrong[1] + " must be refused, got " + code);
		}
		return checks;
	}

	private static JsonObject order(String palette, String layers, int ground, String offset) {
		return JsonParser.parseString(("{'palette':" + palette + ",'layers':" + layers + ",'ground':" + ground + ",'offset':" + offset + "}").replace('\'', '"')).getAsJsonObject();
	}

	private static void check(boolean held, String what) {
		if (!held) throw new AssertionError(what);
		checks++;
	}
}
