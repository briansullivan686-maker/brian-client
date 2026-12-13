package com.pathwalker.movement.mixin;

import net.minecraft.client.player.LocalPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Reads LocalPlayer's double-tap sprint timer, so the simulator starts from the game's own (it is protected). */
@Mixin(LocalPlayer.class)
public interface SprintTimerAccessor {
	@Accessor("sprintTriggerTime")
	int pathwalker$sprintTriggerTime();

	/** Farming walks: the double tap of W that would start a sprint is never left open (Controls.walkOnly). */
	@Accessor("sprintTriggerTime")
	void pathwalker$setSprintTriggerTime(int ticks);
}
