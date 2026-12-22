package dev.agaminggod.mineagen.server.runtime.controller;

import static dev.agaminggod.mineagen.verification.Verify.check;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

public final class ClearLineVerification {
	private ClearLineVerification() {
	}

	public static int verify() {
		check(!ClearLine.enabled(), "off by default");
		BlockGetter level = EmptyBlockGetter.INSTANCE;
		BlockPos cell = new BlockPos(4, 1, 0);
		Vec3 eye = new Vec3(0.5D, 1.6D, 0.5D);
		Map<BlockPos, BlockState> known = new HashMap<>();
		double unknown = ClearLine.open(level, known::get, eye, cell);
		check(unknown > 0.0D && unknown < 1.0D, "cells it does not know may be open, and count less than open ones");
		for (BlockPos at : BlockPos.betweenClosed(-1, -1, -2, 6, 4, 2)) known.put(at.immutable(), Blocks.AIR.defaultBlockState());
		check(ClearLine.open(level, known::get, eye, cell) == 1.0D, "nothing in the way: every line is open");
		check(ClearLine.inTheWay(level, known::get, eye, cell, at -> true) == null, "nothing in the way: nothing to dig");

		for (BlockPos at : BlockPos.betweenClosed(2, -1, -2, 2, 4, 2)) known.put(at.immutable(), Blocks.STONE.defaultBlockState());
		check(ClearLine.open(level, known::get, eye, cell) == 0.0D, "behind a wall: no line");
		BlockPos way = ClearLine.inTheWay(level, known::get, eye, cell, at -> true);
		check(new BlockPos(2, 1, 0).equals(way), "the wall's block on the line to the cell is in the way, not " + way);
		check(ClearLine.inTheWay(level, known::get, eye, cell, at -> false) == null, "a block it may not dig stays");
		known.put(way, Blocks.AIR.defaultBlockState());
		check(ClearLine.open(level, known::get, eye, cell) > 0.0D, "that block out: a line to the cell");
		known.put(way, Blocks.LAVA.defaultBlockState());
		check(ClearLine.open(level, known::get, eye, cell) == 0.0D, "lava hides what is behind it");
		known.put(way, Blocks.TORCH.defaultBlockState());
		check(ClearLine.open(level, known::get, eye, cell) > 0.0D, "a torch does not");
		known.put(way, Blocks.OAK_LEAVES.defaultBlockState());
		check(ClearLine.open(level, known::get, eye, cell) == 0.0D, "leaves hide what is behind them");
		known.put(way, Blocks.GLASS.defaultBlockState());
		check(ClearLine.open(level, known::get, eye, cell) > 0.0D, "glass does not");
		return 13;
	}
}
