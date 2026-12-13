package com.voidclient.gui.mixin;

import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * The GUI engine clicks through the screen's own slot click, the method a mouse click on a slot ends in (it hands the
 * click to the game's MultiPlayerGameMode, which sends it as the game always does). Also where the panel is, to mark slots.
 */
@Mixin(AbstractContainerScreen.class)
public interface ContainerScreenInvoker {
	@Invoker("slotClicked")
	void voidgui$slotClicked(Slot slot, int slotId, int button, ContainerInput input);

	@Accessor("leftPos")
	int voidgui$leftPos();

	@Accessor("topPos")
	int voidgui$topPos();

	@Accessor("imageWidth")
	int voidgui$imageWidth();
}
