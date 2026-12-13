package com.brian.pathwalker.module.impl.qol

import com.brian.pathwalker.config.dsl.impl.category.ConfigCategory
import com.brian.pathwalker.config.theme.Theme
import com.brian.pathwalker.module.base.Module
import com.brian.pathwalker.module.impl.qol.QolPanel.Row
import com.brian.pathwalker.module.impl.qol.QolPanel.startAt
import com.brian.pathwalker.event.impl.TickEvent
import foo.starred.kontext.abstraction.client.extension.client
import foo.starred.kontext.abstraction.gui.MinecraftGui
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items

/**
 * A short list on screen of what you just picked up: "+64 Sand". The same item picked up again soon after adds to its
 * line instead of making a new one, so while mining sand it reads as one running count; each line fades after a while.
 * It watches the inventory itself (what each item adds up to, tick by tick), so items a server puts straight into the
 * inventory count as much as ones picked off the ground. While a screen is open nothing is counted: what comes out of
 * a chest or a crafting grid is not a pickup.
 */
object PickupLogModule : Module(
    "Item Pickup Log",
    "A small list on screen of what you just picked up.",
    ConfigCategory.QOL
) {
    private val seconds by config.slider("Show for", 4, 1, 15, "s")
        .description("How long a line stays before it fades (picking up more of the same item keeps it up).")
    private val most by config.slider("Most lines", 5, 1, 10)
        .description("How many different items it lists at once; the oldest goes first.")
    private val combine by config.switch("Add up the same item", true)
        .description("Picking up more of an item already on the list adds to its line.")

    private class Entry(val stack: ItemStack, var amount: Int, var at: Long)

    private val entries = ArrayDeque<Entry>()

    private val hud by config.hud("Pickup list") {
        preview {
            QolPanel.draw(this, listOf(Row("+128", "Sand", Theme.Green.argb, icon(Items.SAND)), Row("+3", "Cactus", Theme.Green.argb, icon(Items.CACTUS))))
        }
        constrain { QolPanel.size(rows().ifEmpty { listOf(Row("+128", "Sand", icon = icon(Items.SAND))) }) }
        render { QolPanel.draw(this, rows()) }
    }.description("Move it with the arrows or /pathwalker hud.")

    /**
     * An item's picture for the editor's sample, or none before a world is loaded: on the title screen items have no
     * components yet and making one would crash the game.
     */
    private fun icon(item: net.minecraft.world.item.Item): ItemStack? = if (client.level == null) null else runCatching { ItemStack(item) }.getOrNull()

    /** What the inventory held last tick: each item (by id and name) with one of it and how many in all. */
    private var before: Map<String, Pair<ItemStack, Int>>? = null

    init {
        hud.startAt(820f, 200f)
        observable.observe { before = null }
        on<TickEvent.Client.End> { watch() }
    }

    private fun watch() {
        val player = client.player
        if (player == null || MinecraftGui.screen != null) {
            before = null
            return
        }
        val now = HashMap<String, Pair<ItemStack, Int>>()
        val inventory = player.inventory
        for (i in 0 until inventory.containerSize) {
            val stack = inventory.getItem(i)
            if (stack.isEmpty) continue
            val key = BuiltInRegistries.ITEM.getKey(stack.item).toString() + "|" + stack.hoverName.string
            val had = now[key]
            now[key] = (had?.first ?: stack) to ((had?.second ?: 0) + stack.count)
        }
        val was = before
        before = now
        if (was == null) return
        for ((key, item) in now) {
            val gained = item.second - (was[key]?.second ?: 0)
            if (gained > 0) pickedUp(item.first, gained)
        }
    }

    private fun pickedUp(stack: ItemStack, amount: Int) {
        if (stack.isEmpty || amount <= 0) return
        val now = System.currentTimeMillis()
        val same = if (combine) entries.firstOrNull { it.stack.item == stack.item && it.stack.hoverName.string == stack.hoverName.string } else null
        if (same != null) {
            same.amount += amount
            same.at = now
            entries.remove(same)
            entries.addLast(same)
        } else {
            entries.addLast(Entry(stack.copyWithCount(1), amount, now))
        }
        while (entries.size > most) entries.removeFirst()
    }

    private fun rows(): List<Row> {
        val now = System.currentTimeMillis()
        val life = seconds * 1000L
        entries.removeAll { now - it.at > life }
        // Newest at the top; the last half second of a line fades it out.
        return entries.reversed().map {
            val left = life - (now - it.at)
            Row("+${it.amount}", it.stack.hoverName.string, Theme.Green.argb, it.stack, (left / 500f).coerceIn(0f, 1f))
        }
    }

    /** For the checks: how many of an item the list shows now. */
    fun shown(name: String): Int = entries.filter { it.stack.hoverName.string == name }.sumOf { it.amount }
}
