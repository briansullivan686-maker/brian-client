package com.brian.pathwalker.mixin.qol;

import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Where a container screen's panel is, for the Inventory Search box. */
@Mixin(AbstractContainerScreen.class)
public interface ContainerScreenAccessor {
    @Accessor("leftPos")
    int pathwalkerLeftPos();

    @Accessor("topPos")
    int pathwalkerTopPos();

    @Accessor("imageWidth")
    int pathwalkerImageWidth();
}
