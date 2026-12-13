package com.brian.pathwalker.module.impl.qol

import com.brian.pathwalker.config.dsl.impl.category.ConfigCategory
import com.brian.pathwalker.config.theme.Theme
import com.brian.pathwalker.module.base.Module
import com.brian.pathwalker.module.impl.qol.QolPanel.Row
import com.brian.pathwalker.module.impl.qol.QolPanel.startAt
import foo.starred.kontext.abstraction.client.extension.client

/** Frame rate and ping in a small box, each coloured by how good it is. */
object FpsPingModule : Module(
    "FPS / Ping HUD",
    "Your frame rate and ping in a small box.",
    ConfigCategory.HUD
) {
    private val fps by config.switch("FPS", true)
        .description("Frames a second.")
    private val ping by config.switch("Ping", true)
        .description("How long the server takes to answer, in milliseconds (0 in a single player world).")
    private val colours by config.switch("Colours", true)
        .description("Green when good, orange when so-so, red when poor.")

    private val hud by config.hud("FPS and ping box") {
        preview { QolPanel.draw(this, listOf(Row("144", "fps", Theme.Green.argb), Row("38", "ms", Theme.Green.argb))) }
        constrain { QolPanel.size(rows().ifEmpty { listOf(Row("144", "fps"), Row("38", "ms")) }) }
        render { QolPanel.draw(this, rows()) }
    }.description("Move it with the arrows or /pathwalker hud.")

    init {
        hud.startAt(20f, 154f)
    }

    private fun rows(): List<Row> {
        if (client.player == null) return emptyList()
        val rows = mutableListOf<Row>()
        if (fps) {
            val f = client.fps
            rows += Row("$f", "fps", tint(f >= 60, f >= 30))
        }
        if (ping) {
            val ms = latency()
            rows += Row(if (ms < 0) "-" else "$ms", "ms", if (ms < 0) Theme.Text.argb else tint(ms <= 80, ms <= 180))
        }
        return rows
    }

    private fun latency(): Int {
        val player = client.player ?: return -1
        return client.connection?.getPlayerInfo(player.uuid)?.latency ?: -1
    }

    private fun tint(good: Boolean, fair: Boolean): Int = when {
        !colours -> Theme.Text.argb
        good -> Theme.Green.argb
        fair -> Theme.Peach.argb
        else -> Theme.Red.argb
    }
}
