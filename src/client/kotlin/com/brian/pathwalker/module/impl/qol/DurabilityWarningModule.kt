package com.brian.pathwalker.module.impl.qol

import com.brian.pathwalker.config.dsl.impl.category.ConfigCategory
import com.brian.pathwalker.event.impl.TickEvent
import com.brian.pathwalker.module.base.Module
import foo.starred.kontext.abstraction.client.extension.client
import net.minecraft.ChatFormatting
import net.minecraft.client.resources.sounds.SimpleSoundInstance
import net.minecraft.network.chat.Component
import net.minecraft.sounds.SoundEvents
import net.minecraft.world.InteractionHand
import net.minecraft.world.item.ItemStack

/**
 * A sound and a line of text above the hotbar when the tool or weapon in your hand is nearly broken: once when it drops
 * to the level you set, and again at its last few uses. Unbreakable items are never warned about.
 */
object DurabilityWarningModule : Module(
    "Low Durability Warning",
    "A sound and a message when the tool in your hand is nearly broken.",
    ConfigCategory.QOL
) {
    private val at by config.slider("Warn at", 10, 1, 50, "%")
        .description("Warns when the item in your hand has this much of its durability left.")
    private val lastUses by config.slider("Warn again at", 5, 0, 20, "uses")
        .description("A second, louder warning when only this many uses are left (0: none).")
    private val sound by config.switch("Sound", true)
        .description("Plays a sound with the warning.")
    private val offhand by config.switch("Off hand too", true)
        .description("Also watches the item in your other hand.")

    /** Per hand: the item last looked at and the warnings already given for it (1 = the first, 2 = the last uses). */
    private val seen = arrayOfNulls<ItemStack>(2)
    private val given = IntArray(2)

    /** For the checks: the last warning given. */
    var lastWarning: String? = null
        private set

    init {
        on<TickEvent.Client.End> {
            val player = client.player ?: return@on
            check(0, player.getItemInHand(InteractionHand.MAIN_HAND))
            if (offhand) check(1, player.getItemInHand(InteractionHand.OFF_HAND)) else given[1] = 0
        }
    }

    private fun check(hand: Int, stack: ItemStack) {
        if (stack.isEmpty || !stack.isDamageableItem) {
            seen[hand] = null
            given[hand] = 0
            return
        }
        // A different item: start again (the same one keeps its warnings as it wears down).
        if (seen[hand]?.let { ItemStack.isSameItem(it, stack) } != true) given[hand] = 0
        seen[hand] = stack
        val max = stack.maxDamage
        val left = max - stack.damageValue
        val lowAt = Math.max(1, Math.ceil(max * at / 100.0).toInt())
        when {
            left > lowAt -> given[hand] = 0
            lastUses > 0 && left <= lastUses && given[hand] < 2 -> {
                given[hand] = 2
                warn(stack, left, true)
            }
            given[hand] < 1 -> {
                given[hand] = 1
                warn(stack, left, false)
            }
        }
    }

    private fun warn(stack: ItemStack, left: Int, last: Boolean) {
        val text = "${stack.hoverName.string}: $left ${if (left == 1) "use" else "uses"} left"
        lastWarning = text
        client.player?.sendOverlayMessage(Component.literal(text).withStyle(if (last) ChatFormatting.RED else ChatFormatting.GOLD))
        if (sound) {
            val event = if (last) SoundEvents.ITEM_BREAK.value() else SoundEvents.NOTE_BLOCK_PLING.value()
            client.soundManager.play(SimpleSoundInstance.forUI(event, if (last) 0.8f else 1.6f, 0.9f))
        }
    }
}
