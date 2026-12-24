package dev.agaminggod.mineagen.compat.mixin;

import com.mojang.brigadier.ParseResults;
import net.minecraft.commands.ParseBox;
import net.minecraft.commands.ParseContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 26.4 keeps the parsed command to itself; the audit reads which command it was. */
@Mixin(ParseBox.Result.class)
public interface ParseBoxResultAccessor {
	@Accessor("parseResults")
	ParseResults<ParseContext> mineagen$parseResults();
}
