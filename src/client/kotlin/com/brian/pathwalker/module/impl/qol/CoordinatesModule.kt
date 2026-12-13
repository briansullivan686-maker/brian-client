package com.brian.pathwalker.module.impl.qol

import com.brian.pathwalker.config.dsl.impl.category.ConfigCategory
import com.brian.pathwalker.config.theme.Theme
import com.brian.pathwalker.module.base.Module
import com.brian.pathwalker.module.impl.qol.QolPanel.Row
import com.brian.pathwalker.module.impl.qol.QolPanel.startAt
import foo.starred.kontext.abstraction.client.extension.client
import net.minecraft.util.Mth

/** Where you are: x, y, z, which way you face and the biome, in a small box. */
object CoordinatesModule : Module(
    "Coordinates HUD",
    "Your x, y, z, facing direction and biome in a small box.",
    ConfigCategory.HUD
) {
    private val decimals by config.switch("Decimals", false)
        .description("Shows a tenth of a block too (12.5 rather than 12).")
    private val facing by config.switch("Facing", true)
        .description("Which way you look: north, south, east or west, and the angle.")
    private val biome by config.switch("Biome", true)
        .description("The biome you are standing in.")

    private val hud by config.hud("Coordinates box") {
        preview { QolPanel.draw(this, sample()) }
        constrain { QolPanel.size(rows() ?: sample()) }
        render { rows()?.let { QolPanel.draw(this, it) } }
    }.description("Move it with the arrows or /pathwalker hud.")

    init {
        hud.startAt(20f, 196f)
    }

    private fun number(v: Double): String = if (decimals) "%.1f".format(v) else "${Mth.floor(v)}"

    private fun rows(): List<Row>? {
        val player = client.player ?: return null
        val rows = mutableListOf(
            Row(number(player.x), "x"),
            Row(number(player.y), "y"),
            Row(number(player.z), "z"),
        )
        if (facing) rows += Row(direction(player.yRot), "%.0f°".format(Mth.wrapDegrees(player.yRot)), Theme.Lavender.argb)
        if (biome) {
            val level = client.level
            val name = level?.getBiome(player.blockPosition())?.unwrapKey()?.map { pretty(it.identifier().path) }?.orElse(null)
            if (name != null) rows += Row(name, "", Theme.Subtext0.argb)
        }
        return rows
    }

    private fun sample(): List<Row> = listOf(
        Row("205", "x"), Row("77", "y"), Row("-385", "z"),
        Row("North", "-178°", Theme.Lavender.argb), Row("Desert", "", Theme.Subtext0.argb),
    )

    /** North, east, south or west, from the game's yaw (0 = south, 90 = west). */
    fun direction(yaw: Float): String {
        val names = arrayOf("South", "South West", "West", "North West", "North", "North East", "East", "South East")
        val i = Math.floorMod(Math.round(Mth.wrapDegrees(yaw) / 45f), 8)
        return names[i]
    }

    private fun pretty(path: String): String = path.split('_').joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }
}
