package com.brian.pathwalker.module.impl.qol

import com.brian.pathwalker.config.dsl.impl.category.ConfigCategory
import com.brian.pathwalker.config.theme.Theme
import com.brian.pathwalker.mixin.qol.ContainerScreenAccessor
import com.brian.pathwalker.module.base.Module
import foo.starred.kontext.abstraction.client.extension.client
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents
import net.fabricmc.fabric.api.client.screen.v1.ScreenKeyboardEvents
import net.fabricmc.fabric.api.client.screen.v1.ScreenMouseEvents
import net.fabricmc.fabric.api.client.screen.v1.Screens
import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen
import net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.network.chat.Component
import net.minecraft.world.item.ItemStack

/**
 * A search box over chests and your inventory. What you type lights up the items whose name has it (or whose id does:
 * "sand" finds Sand and Red Sand) and dims the rest. Click the box to type; Enter or Escape stops typing, and while you
 * type the inventory key, the number keys and Q type letters instead of doing what they usually do.
 */
object InventorySearchModule : Module(
    "Inventory Search",
    "A search box in chests and your inventory that lights up matching items.",
    ConfigCategory.QOL
) {
    private val dim by config.switch("Dim the rest", true)
        .description("Darkens the items that don't match, so the ones that do stand out.")
    private val keep by config.switch("Keep the search", false)
        .description("Keeps what you typed for the next chest. Off: each chest starts with an empty box.")

    private var query = ""
    private var box: EditBox? = null

    init {
        ScreenEvents.AFTER_INIT.register { _, screen, _, _ ->
            box = null
            if (!enabled || screen !is AbstractContainerScreen<*> || screen is CreativeModeInventoryScreen) return@register
            val at = screen as ContainerScreenAccessor
            val width = 110
            val b = EditBox(client.font, at.pathwalkerLeftPos() + (at.pathwalkerImageWidth() - width) / 2, at.pathwalkerTopPos() - 16, width, 12,
                Component.literal("Search"))
            b.setHint(Component.literal("Search items").withStyle(EditBox.SEARCH_HINT_STYLE))
            b.setMaxLength(50)
            b.value = query
            b.setResponder { query = it }
            Screens.getWidgets(screen).add(b)
            box = b

            ScreenKeyboardEvents.allowKeyPress(screen).register { _, event ->
                val typing = box?.takeIf { it.isFocused } ?: return@register true
                when (event.key()) {
                    InputConstants.KEY_ESCAPE, InputConstants.KEY_RETURN, InputConstants.KEY_NUMPADENTER -> typing.isFocused = false
                    else -> typing.keyPressed(event)
                }
                false
            }
            ScreenMouseEvents.allowMouseClick(screen).register { _, event ->
                box?.let { if (!it.isMouseOver(event.x(), event.y())) it.isFocused = false }
                true
            }
            ScreenEvents.afterExtract(screen).register { _, graphics, _, _, _ -> slotsDrawn(graphics, screen) }
            ScreenEvents.remove(screen).register {
                if (!keep) query = ""
                box = null
            }
        }
    }

    private fun wanted(): String? = query.trim().lowercase().takeIf { enabled && it.isNotEmpty() }

    fun matches(stack: ItemStack, q: String): Boolean {
        if (stack.isEmpty) return false
        if (stack.hoverName.string.lowercase().contains(q)) return true
        val id = BuiltInRegistries.ITEM.getKey(stack.item).path.replace('_', ' ')
        return id.contains(q)
    }

    /**
     * Once the screen is drawn: a new layer first (the GUI draws plain boxes before pictures within one layer, so the
     * lighting would otherwise go under the inventory's own picture), then each slot, where the screen puts it.
     */
    private fun slotsDrawn(graphics: GuiGraphicsExtractor, screen: AbstractContainerScreen<*>) {
        val q = wanted() ?: return
        val at = screen as ContainerScreenAccessor
        graphics.nextStratum()
        graphics.pose().pushMatrix()
        graphics.pose().translate(at.pathwalkerLeftPos().toFloat(), at.pathwalkerTopPos().toFloat())
        for (slot in screen.menu.slots) {
            if (!slot.isActive) continue
            val x = slot.x
            val y = slot.y
            if (matches(slot.item, q)) {
                // Green, as the Void accent is the grey of the slots themselves.
                graphics.fill(x, y, x + 16, y + 16, Theme.Green.alpha(0.35f))
                graphics.outline(x - 1, y - 1, 18, 18, Theme.Green.argb)
            } else if (dim) {
                graphics.fill(x, y, x + 16, y + 16, 0xB0101012.toInt())
            }
        }
        graphics.pose().popMatrix()
    }

    /** For the checks: type into the box as if by hand, and see what matches. */
    fun search(text: String) {
        box?.value = text
        query = text
    }

    val boxShown: Boolean
        get() = box != null
}
