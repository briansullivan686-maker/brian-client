package com.pathwalker.movement.mixin;

import net.minecraft.client.MouseHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Test runs only (SandTest): the game holds the attack key only while it has the mouse, and a test window is not in front.
 * This lets a test say the mouse is held, so the key is read as it is in play.
 */
@Mixin(MouseHandler.class)
public interface MouseGrabAccessor {
	@Accessor("mouseGrabbed")
	void pathwalker$setMouseGrabbed(boolean grabbed);
}
