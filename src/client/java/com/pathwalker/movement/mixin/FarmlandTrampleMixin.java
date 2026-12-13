package com.pathwalker.movement.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.FarmlandBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Development only, while a farming test runs (SandTest.noTrample): landing on farmland leaves it farmland, as on the
 * server, where a jump never turns a field to dirt. Otherwise the game is as it is.
 */
@Mixin(FarmlandBlock.class)
public class FarmlandTrampleMixin {
	@Inject(method = "fallOn", at = @At("HEAD"), cancellable = true)
	private void pathwalker$noTrample(Level level, BlockState state, BlockPos pos, Entity entity, double fallDistance, CallbackInfo info) {
		if (com.pathwalker.testing.SandTest.noTrample()) {
			info.cancel();
		}
	}
}
