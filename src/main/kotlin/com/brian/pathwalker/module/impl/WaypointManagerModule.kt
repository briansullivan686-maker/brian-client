package com.brian.pathwalker.module.impl

import com.brian.pathwalker.api.messaging.Chat
import com.brian.pathwalker.config.dsl.impl.category.ConfigCategory
import com.brian.pathwalker.module.base.Module

/**
 * Small second module so the GUI shows more than one category. Holds the
 * shared waypoint list that [PathWalkerModule] reads and displays.
 */
object WaypointManagerModule : Module(
    "Waypoint Manager",
    "Stores the list of waypoints used by Path Walker.",
    ConfigCategory.PATHING,
    default = true
) {
    private val maxWaypoints by config.slider("Max Waypoints", 64, 1, 256).description("Oldest waypoints are dropped past this count.")
    private val announce by config.switch("Announce Changes", true).description("Print a chat message when the list changes.")

    /** Waypoints as integer block coordinates. Not persisted: see TODO below. */
    val waypoints: MutableList<Triple<Int, Int, Int>> = mutableListOf()

    fun add(x: Int, y: Int, z: Int) {
        waypoints += Triple(x, y, z)
        while (waypoints.size > maxWaypoints) waypoints.removeAt(0)
        if (announce) Chat.info("Added waypoint #${waypoints.size} at $x, $y, $z")
    }

    fun clear() {
        val count = waypoints.size
        waypoints.clear()
        if (announce) Chat.info("Cleared $count waypoint(s)")
    }

    // TODO: persist waypoints with JsonStore("waypoints") if you need them across restarts.
}
