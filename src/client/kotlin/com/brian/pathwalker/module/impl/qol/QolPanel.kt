package com.brian.pathwalker.module.impl.qol

import com.brian.pathwalker.config.dsl.impl.builders.hud.ConfigHudBuilder
import com.brian.pathwalker.config.ConfigManager
import com.brian.pathwalker.config.theme.Theme
import foo.starred.cascade.graphics.extensions.rectangle.rounded.roundedRectangle
import foo.starred.cascade.graphics.font.CascadeFonts
import foo.starred.cascade.graphics.geometry.CascadeGeometricRadius
import foo.starred.kontext.api.text.parser.impl.parse
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.world.item.ItemStack
import org.joml.Matrix3x2f
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The small boxes the QOL modules put on screen (coordinates, FPS and ping, the clock, the pickup log), drawn the way the
 * trip status HUD is: a dark rounded panel with a hairline round it. Each row is a figure and what it is, the figures
 * lined up in one column; a row may start with an item's picture and fade out on its own.
 */
object QolPanel {
    private const val PAD = 6f
    private const val SIZE = 8.5f
    private const val GAP = 5f
    private const val ROW_GAP = 2f
    private const val ICON = 11f

    class Row(
        val value: String,
        val label: String = "",
        val color: Int = Theme.Text.argb,
        val icon: ItemStack? = null,
        val alpha: Float = 1f,
    )

    private fun line(): Float = CascadeFonts.sans.regular.height * SIZE

    private fun width(text: String): Float = if (text.isEmpty()) 0f else CascadeFonts.sans.width(text.parse(), SIZE)

    private fun rowHeight(rows: List<Row>): Float = if (rows.any { it.icon != null }) max(line(), ICON) else line()

    private fun valueColumn(rows: List<Row>): Float =
        (if (rows.any { it.icon != null }) ICON + GAP else 0f) + (rows.maxOfOrNull { width("<bold>${it.value}") } ?: 0f)

    /** The panel's size for these rows: for the HUD editor and the element's box. */
    fun size(rows: List<Row>, least: Float = 40f): Pair<Float, Float> {
        if (rows.isEmpty()) return least to (2f * PAD + line())
        val labels = rows.maxOf { width(it.label) }
        val w = 2f * PAD + valueColumn(rows) + (if (labels > 0f) GAP + labels else 0f)
        val h = 2f * PAD + rows.size * rowHeight(rows) + (rows.size - 1) * ROW_GAP
        return max(w, least) to h
    }

    fun draw(graphics: GuiGraphicsExtractor, rows: List<Row>, fade: Float = 1f, least: Float = 40f) = with(graphics) {
        if (rows.isEmpty() || fade <= 0f) return
        val (w, h) = size(rows, least)
        val matrix = Matrix3x2f(pose())
        roundedRectangle(-0.75f, -0.75f, w + 1.5f, h + 1.5f, faded(Theme.Surface2.alpha(0.55f), fade), CascadeGeometricRadius(6.75f), matrix)
        roundedRectangle(0f, 0f, w, h, faded(Theme.Crust.alpha(0.88f), fade), CascadeGeometricRadius(6f), matrix)
        val rh = rowHeight(rows)
        val icons = rows.any { it.icon != null }
        val labelX = PAD + valueColumn(rows) + GAP
        var y = PAD
        for (row in rows) {
            val a = fade * row.alpha
            var x = PAD
            if (icons) {
                row.icon?.let { stack ->
                    pose().pushMatrix()
                    pose().translate(x, y + (rh - ICON) / 2f)
                    pose().scale(ICON / 16f)
                    item(stack, 0, 0)
                    pose().popMatrix()
                }
                x += ICON + GAP
            }
            val ty = y + (rh - line()) / 2f
            text(this, "<bold>${row.value}", x, ty, faded(row.color, a))
            if (row.label.isNotEmpty()) text(this, row.label, labelX, ty, faded(Theme.Overlay0.argb, a))
            y += rh + ROW_GAP
        }
    }

    private fun text(graphics: GuiGraphicsExtractor, text: String, x: Float, y: Float, color: Int) {
        if (text.isEmpty()) return
        CascadeFonts.sans.extract(graphics, text.parse(), x, y, color, false, SIZE, false)
    }

    fun faded(argb: Int, fade: Float): Int =
        if (fade >= 1f) argb else ((((argb ushr 24) * fade).roundToInt().coerceIn(0, 255)) shl 24) or (argb and 0xFFFFFF)

    /**
     * Puts a HUD element somewhere of its own while it is still where every element starts (20, 20, on the trip status
     * HUD), so the QOL boxes don't all start on top of each other. One moved by hand is left where it was put.
     */
    fun ConfigHudBuilder.startAt(x: Float, y: Float): ConfigHudBuilder = apply {
        val savedX = (ConfigManager.get("$key.x") as? Number)?.toFloat()
        val savedY = (ConfigManager.get("$key.y") as? Number)?.toFloat()
        if ((savedX == null || savedX == 20f) && (savedY == null || savedY == 20f)) {
            coordinate.x = x
            coordinate.y = y
        }
    }
}
