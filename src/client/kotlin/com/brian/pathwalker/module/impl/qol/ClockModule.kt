package com.brian.pathwalker.module.impl.qol

import com.brian.pathwalker.config.dsl.impl.category.ConfigCategory
import com.brian.pathwalker.module.base.Module
import com.brian.pathwalker.module.impl.qol.QolPanel.Row
import com.brian.pathwalker.module.impl.qol.QolPanel.startAt
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/** The real time, in a small box. */
object ClockModule : Module(
    "Clock HUD",
    "The real time in a small box.",
    ConfigCategory.HUD
) {
    private val hours24 by config.switch("24-hour", false)
        .description("17:05 rather than 5:05 PM.")
    private val seconds by config.switch("Seconds", false)
        .description("Shows the seconds too.")

    private val hud by config.hud("Clock box") {
        preview { QolPanel.draw(this, listOf(Row("5:05 PM")), least = 0f) }
        constrain { QolPanel.size(listOf(Row(now())), least = 0f) }
        render { QolPanel.draw(this, listOf(Row(now())), least = 0f) }
    }.description("Move it with the arrows or /pathwalker hud.")

    init {
        hud.startAt(20f, 130f)
    }

    fun now(): String {
        val pattern = (if (hours24) "HH:mm" else "h:mm") + (if (seconds) ":ss" else "") + (if (hours24) "" else " a")
        return LocalTime.now().format(DateTimeFormatter.ofPattern(pattern, java.util.Locale.ENGLISH))
    }
}
