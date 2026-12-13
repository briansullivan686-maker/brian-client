package com.pathwalker.movement.mixin;

import com.mojang.blaze3d.platform.InputConstants;
import com.pathwalker.movement.InputLock;
import net.minecraft.client.KeyMapping;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * InputLock: while something runs, the keys from your keyboard that move you, click, jump and so on are dropped where
 * the game sets them. What the walker and the miners press themselves (KeyMapping.setDown) is not touched.
 */
@Mixin(KeyMapping.class)
public class KeyLockMixin {
	@Inject(method = "set", at = @At("HEAD"), cancellable = true)
	private static void pathwalker$lockSet(InputConstants.Key key, boolean down, CallbackInfo ci) {
		if (InputLock.dropKey(key)) {
			ci.cancel();
		}
	}

	@Inject(method = "click", at = @At("HEAD"), cancellable = true)
	private static void pathwalker$lockClick(InputConstants.Key key, CallbackInfo ci) {
		if (InputLock.dropKey(key)) {
			ci.cancel();
		}
	}
}
