package com.brian.pathwalker.module.impl

import com.brian.pathwalker.config.theme.Theme
import com.pathwalker.PathWalkerClient
import com.pathwalker.navigation.NavigationController
import foo.starred.cascade.graphics.extensions.rectangle.rounded.roundedRectangle
import foo.starred.cascade.graphics.font.CascadeFonts
import foo.starred.cascade.graphics.geometry.CascadeGeometricRadius
import foo.starred.kontext.abstraction.client.extension.client
import foo.starred.kontext.api.text.parser.impl.parse
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.core.BlockPos
import net.minecraft.world.phys.Vec3
import org.joml.Matrix3x2f
import kotlin.math.roundToInt

/**
 * The trip status HUD: what Brian Client is doing (walking, teleporting, finding a route, paused), where to, how far is
 * left, how fast and how long, with a bar for the way done. It shows only while a trip is under way and for a few seconds
 * after it ends, saying how it ended. It replaces the old debug text for players; that is drawn in development games only
 * (com.pathwalker.gui.DebugOverlay). Placed with /pathwalker hud; switched on and off in Pathfinding, Display.
 * While the Sand Miner digs it shows that instead: how long, how much sand, how fast, and the loop it is on.
 */
object TravelHud {
    const val WIDTH = 184f
    private const val PAD = 10f
    private const val VALUE = 12.5f
    private const val LABEL = 7f
    private const val TITLE = 10.5f
    private const val BODY = 8.5f
    private const val SMALL = 8f
    private const val BAR = 3f

    /** How long the ending stays up, and the last part of it, in which it fades. */
    private const val ENDING_TICKS = 100
    private const val FADE_TICKS = 20

    private class Shown(
        val title: String,
        val color: Int,
        val elapsed: String,
        val destination: BlockPos?,
        val teleports: Int,
        /** Up to three figures side by side, each with what it is under it. */
        val stats: List<Pair<String, String>>,
        val progress: Double,
        val detail: String,
        /** The line under the title, where a trip says where to. */
        val line: String? = null,
        /** Whether it has the progress bar; without, the panel is that much shorter. */
        val bar: Boolean = true,
    )

    // Where the player was over the last second, for the speed.
    private val positions = ArrayDeque<Vec3>()
    private var tripWas = false
    private var walkerWas = false
    private var startDistance = 0.0
    private var lastProgress = 0.0
    // How far the player has gone on this trip, teleports included, and in how many ticks: for how it ended.
    private var travelled = 0.0
    private var tripTicks = 0
    private var ending: Shown? = null
    private var endingTicks = 0
    // Ticks the panel has been up, for fading it in, and the bar as drawn, which runs to where it should be and does not jump.
    private var shownTicks = 0
    private var barShown = 0f
    private var sandWas = false

    private val miner get() = PathWalkerClient.sandMiner()
    private fun sanding(): Boolean = miner?.isMining == true
    private val farmer get() = PathWalkerClient.farmer()
    private fun farming(): Boolean = farmer?.isMining == true
    private val mithril get() = PathWalkerClient.mithrilMiner()
    private fun mining(): Boolean = mithril?.isMining == true
    private val forager get() = PathWalkerClient.forager()
    private fun foraging(): Boolean = forager?.isMining == true

    fun init() {
        ClientTickEvents.END_CLIENT_TICK.register { tick() }
    }

    private val navigation get() = PathWalkerClient.navigation()
    private val pilot get() = PathWalkerClient.aotv()

    /** A trip of the walker's (the pilot's flights within it included), paused ones too, but not a route only shown. */
    private fun walkerTrip(): Boolean {
        val nav = navigation ?: return false
        return (nav.isActive || nav.state() == NavigationController.State.PAUSED) && !nav.isShowingRouteOnly
    }

    /** A teleport trip started on its own (/pathwalker aotv), with the walker not involved. */
    private fun pilotTrip(): Boolean = !walkerTrip() && pilot?.isTravelling == true

    private fun destination(): BlockPos? = if (walkerTrip()) navigation?.destination() else pilot?.goal()

    private fun tick() {
        val player = client.player
        if (player == null) {
            positions.clear()
            tripWas = false
            ending = null
            return
        }
        positions.addLast(player.position())
        while (positions.size > 21) positions.removeFirst()

        val sand = sanding()
        if (sand != sandWas) {
            // The Sand Miner's own walks are not trips: their ends and restarts are not shown, only how the digging ended.
            ending = if (sand) null else sandEnding()
            endingTicks = 0
            if (sand) barShown = 0f
            sandWas = sand
        }
        // Farming's walks to the next field are not trips either: while it farms, only its own panel.
        if (farming() || mining() || foraging()) {
            ending = null
            tripWas = false
        }
        val trip = !sand && !farming() && !mining() && !foraging() && (walkerTrip() || pilotTrip())
        if (trip && !tripWas) {
            startDistance = distanceTo(destination())
            lastProgress = 0.0
            travelled = 0.0
            tripTicks = 0
            ending = null
        }
        if (trip) {
            lastProgress = progress()
            if (positions.size >= 2) travelled += positions[positions.size - 1].distanceTo(positions[positions.size - 2])
            tripTicks++
            walkerWas = walkerTrip()
        }
        if (!trip && tripWas && !sand && ending == null) {
            ending = endingNow()
            endingTicks = 0
        } else if (ending != null && ++endingTicks > ENDING_TICKS) {
            ending = null
        }
        shownTicks = if (trip || sand || farming() || mining() || foraging() || ending != null) shownTicks + 1 else 0
        if (trip && !tripWas) barShown = 0f
        tripWas = trip
    }

    private fun distanceTo(goal: BlockPos?): Double {
        val player = client.player ?: return 0.0
        goal ?: return 0.0
        return player.position().distanceTo(Vec3.atBottomCenterOf(goal))
    }

    private fun progress(): Double = if (startDistance <= 0.5) 1.0 else (1.0 - distanceTo(destination()) / startDistance).coerceIn(0.0, 1.0)

    /** Blocks a second over the last second, teleports included. */
    private fun speed(): Double {
        if (positions.size < 2) return 0.0
        return positions.last().distanceTo(positions.first()) / ((positions.size - 1) / 20.0)
    }

    /** While the Sand Miner digs. */
    private fun sandNow(): Shown? {
        val m = miner ?: return null
        val loops = m.loopsTurned()
        val key = SandMinerModule.keyName()
        return Shown("Sand Miner", Theme.Peach.argb, clock(m.ticks()), null, 0, sandStats(m.ticks(), true), loops - kotlin.math.floor(loops),
            "Loop ${loops.toInt() + 1}" + (key?.let { " · $it to stop" } ?: ""), "Digging, left click held")
    }

    /** While Farming farms (its walks to the next field included). */
    private fun farmNow(): Shown? {
        val m = farmer ?: return null
        val broken = com.pathwalker.mining.MinedBlocks.count()
        val minutes = m.ticks() / 1200.0
        val stats = listOf("$broken" to "crops broken", (if (minutes >= 10.0 / 60.0) "${(broken / minutes).roundToInt()}" else "-") to "crops / min")
        val key = FarmingModule.keyName()
        return Shown("Farming", Theme.Green.argb, clock(m.ticks()), null, 0, stats, 1.0, key?.let { "$it to stop" } ?: "", "Harvesting, left click held")
    }

    /** While the Mithril Miner mines: blocks mined and a minute; no bar. */
    private fun mithrilNow(): Shown? {
        val m = mithril ?: return null
        val minutes = m.ticks() / 1200.0
        val stats = listOf("${m.mined()}" to "mined", (if (minutes >= 10.0 / 60.0) "${(m.mined() / minutes).roundToInt()}" else "-") to "blocks / min")
        val key = MithrilMinerModule.keyName()
        val digging = m.digging()
        return Shown("Mithril Miner", Theme.Blue.argb, clock(m.ticks()), null, 0, stats, 0.0, key?.let { "$it to stop" } ?: "",
            digging?.let { "Mining $it" } ?: m.status(), bar = false)
    }

    /** While Foraging chops: trees and logs, logs a minute, which tree now; no bar. Its walks between trees are not trips. */
    private fun forageNow(): Shown? {
        val m = forager ?: return null
        val minutes = m.ticks() / 1200.0
        val perMinute = if (minutes >= 10.0 / 60.0) "${(m.logs() / minutes).roundToInt()}" else "-"
        val stats = listOf("${m.chopped()}" to "trees", "${m.logs()}" to "logs", perMinute to "logs / min")
        val key = ForagingModule.keyName()
        val left = m.skipped().takeIf { it > 0 }?.let { " · $it left out" } ?: ""
        return Shown("Foraging", Theme.Green.argb, clock(m.ticks()), null, 0, stats, 0.0,
            (key?.let { "$it to stop · " } ?: "") + "${m.standing()} marked trees up" + left, m.doing(), bar = false)
    }

    /** How the digging ended, kept up for a few seconds. */
    private fun sandEnding(): Shown? {
        val m = miner ?: return null
        val why = m.status()
        val hurt = why.startsWith("Hurt")
        return Shown("Sand Miner stopped", if (hurt) Theme.Red.argb else Theme.Overlay0.argb, clock(m.ticks()), null, 0, sandStats(m.ticks(), false), 1.0,
            why.takeUnless { it == "Stopped" } ?: "", "${m.loopsTurned().toInt()} loops")
    }

    private fun sandStats(ticks: Int, moving: Boolean): List<Pair<String, String>> {
        val dug = com.pathwalker.mining.MinedBlocks.count()
        val minutes = ticks / 1200.0
        val parts = mutableListOf("$dug" to "sand dug")
        parts += (if (minutes >= 10.0 / 60.0) "${(dug / minutes).roundToInt()}" else "-") to "sand / min"
        if (moving) parts += "%.1f".format(speed()) to "blocks / sec"
        return parts
    }

    private fun shownNow(): Shown? {
        if (sanding()) return sandNow()
        if (farming()) return farmNow()
        if (mining()) return mithrilNow()
        if (foraging()) return forageNow()
        if (sandWas || ending?.title == "Sand Miner stopped") return ending
        val nav = navigation
        if (nav != null && walkerTrip()) {
            val state = nav.state()
            val flying = nav.pilotHasTrip()
            val (title, color) = when {
                state == NavigationController.State.PAUSED -> "Paused" to Theme.Peach.argb
                flying -> "Teleporting" to Theme.Mauve.argb
                state == NavigationController.State.PLANNING -> "Finding a route" to Theme.Blue.argb
                state == NavigationController.State.WAITING_FOR_WORLD -> "Waiting for the world" to Theme.Blue.argb
                state == NavigationController.State.SETTLING -> "Arriving" to Theme.Green.argb
                else -> "Walking" to Theme.Lavender.argb
            }
            val detail = when {
                state == NavigationController.State.PAUSED -> "/pathwalker resume carries on, M stops"
                flying -> pilot?.status() ?: ""
                nav.statusMessage().startsWith("Following") -> "On the route"
                else -> nav.statusMessage()
            }
            val left = distanceTo(nav.destination())
            val eta = nav.estimatedSecondsRemaining().takeIf { it >= 0.0 && !flying } ?: guessEta(left)
            return Shown(title, color, clock(nav.tripTicks()), nav.destination(), nav.teleportsSoFar(), stats(left, eta, state != NavigationController.State.PAUSED),
                progress(), detail)
        }
        val aotv = pilot
        if (aotv != null && pilotTrip()) {
            val left = distanceTo(aotv.goal())
            return Shown("Teleporting", Theme.Mauve.argb, clock(aotv.ticks()), aotv.goal(), aotv.teleports(), stats(left, guessEta(left), true), progress(), aotv.status())
        }
        return ending
    }

    /** How the trip just ended, kept up for a few seconds. */
    private fun endingNow(): Shown? {
        val nav = navigation
        val aotv = pilot
        if (nav != null && walkerWas) {
            val (title, color, detail) = when (nav.state()) {
                NavigationController.State.ARRIVED -> Triple("Arrived", Theme.Green.argb, "")
                NavigationController.State.FAILED -> Triple("Couldn't get there", Theme.Red.argb, nav.statusMessage())
                else -> Triple("Stopped", Theme.Overlay0.argb, nav.statusMessage().takeUnless { it == "Stopped" } ?: "")
            }
            val arrived = nav.state() == NavigationController.State.ARRIVED
            return Shown(title, color, clock(nav.tripTicks()), nav.destination(), nav.teleportsSoFar(), summary(),
                if (arrived) 1.0 else lastProgress, detail)
        }
        if (aotv != null) {
            val ok = aotv.succeeded()
            return Shown(if (ok) "Arrived" else "Stopped", if (ok) Theme.Green.argb else Theme.Overlay0.argb, clock(aotv.ticks()), aotv.goal(), aotv.teleports(),
                summary(), if (ok) 1.0 else lastProgress, if (ok) "" else aotv.result() ?: "")
        }
        return null
    }

    private fun guessEta(left: Double): Double {
        val speed = speed()
        return if (speed > 1.0) left / speed else -1.0
    }

    private fun stats(left: Double, eta: Double, moving: Boolean): List<Pair<String, String>> {
        val parts = mutableListOf("${left.roundToInt()}" to "blocks left")
        if (moving) {
            parts += "%.1f".format(speed()) to "blocks / sec"
            if (eta >= 0.0) parts += duration(eta) to "to go"
        }
        return parts
    }

    /** For a trip that has ended: how far it went and how fast on average (the time is on the right, the teleports too). */
    private fun summary(): List<Pair<String, String>> {
        if (travelled < 0.5) return emptyList()
        val seconds = tripTicks / 20.0
        val went = "${travelled.roundToInt()}" to "blocks"
        return if (seconds < 0.5) listOf(went) else listOf(went, "%.1f".format(travelled / seconds) to "blocks / sec")
    }

    private fun clock(ticks: Int): String {
        val seconds = ticks / 20.0
        return if (seconds < 60.0) "%.1fs".format(seconds) else "%d:%02d".format((seconds / 60).toInt(), (seconds % 60).toInt())
    }

    private fun duration(seconds: Double): String {
        val s = seconds.roundToInt().coerceAtLeast(1)
        return if (s < 60) "${s}s" else "${s / 60}m ${"%02d".format(s % 60)}s"
    }

    private fun lineHeight(size: Float): Float = CascadeFonts.sans.regular.height * size

    /** The panel's height: the same whatever it shows, so it doesn't jump about. */
    fun height(): Float = PAD + lineHeight(TITLE) + 3f + lineHeight(BODY) + 7f + lineHeight(VALUE) + lineHeight(LABEL) + 7f + BAR + 6f + lineHeight(SMALL) + PAD

    fun render(graphics: GuiGraphicsExtractor) {
        val shown = shownNow() ?: return
        val fade = (if (shown === ending) ((ENDING_TICKS - endingTicks) / FADE_TICKS.toFloat()).coerceIn(0f, 1f) else 1f) * (shownTicks / 5f).coerceIn(0f, 1f)
        if (fade <= 0f) return
        // The loop's bar starts again from nothing at each new loop instead of running back.
        if (shown.progress.toFloat() < barShown - 0.5f) barShown = 0f
        barShown += (shown.progress.toFloat() - barShown) * 0.12f
        draw(graphics, shown, fade, barShown)
    }

    /** What the HUD editor shows where it goes. */
    fun preview(graphics: GuiGraphicsExtractor) {
        draw(graphics, Shown("Teleporting", Theme.Mauve.argb, "8.4s", BlockPos(-120, 75, 340), 12, listOf("84" to "blocks left", "27.5" to "blocks / sec", "3s" to "to go"), 0.62, "Landing"), 1f, 0.62f)
    }

    private fun draw(graphics: GuiGraphicsExtractor, shown: Shown, fade: Float, bar: Float) = with(graphics) {
        val h = height() - (if (shown.bar) 0f else BAR + 6f)
        val matrix = Matrix3x2f(pose())
        // A hairline round the panel, as the menu's panels have, then the panel, with a breath of the state's colour.
        roundedRectangle(-0.75f, -0.75f, WIDTH + 1.5f, h + 1.5f, faded(Theme.Surface2.alpha(0.55f), fade), CascadeGeometricRadius(7.75f), matrix)
        roundedRectangle(0f, 0f, WIDTH, h, faded(Theme.Crust.alpha(0.90f), fade), CascadeGeometricRadius(7f), matrix)
        roundedRectangle(0f, 0f, WIDTH, h, faded(withAlpha(shown.color, 0.06f), fade), CascadeGeometricRadius(7f), matrix)

        var y = PAD
        // The title, with a dot of its colour, and the time on the right.
        val title = lineHeight(TITLE)
        roundedRectangle(PAD, y + title / 2f - 3f, 6f, 6f, faded(shown.color, fade), CascadeGeometricRadius(3f), matrix)
        text(this, "<bold>${shown.title}", PAD + 11f, y, faded(shown.color, fade), TITLE)
        textRight(this, shown.elapsed, WIDTH - PAD, y + (title - lineHeight(BODY)) / 2f, faded(Theme.Subtext0.argb, fade), BODY)
        y += title + 3f

        val where = shown.line ?: shown.destination?.let { "To ${it.x}, ${it.y}, ${it.z}" } ?: ""
        text(this, where, PAD, y, faded(Theme.Subtext0.argb, fade), BODY)
        if (shown.teleports > 0) textRight(this, "${shown.teleports} tp", WIDTH - PAD, y, faded(Theme.Mauve.alpha(0.9f), fade), BODY)
        y += lineHeight(BODY) + 7f

        val column = (WIDTH - 2f * PAD) / 3f
        for ((i, figure) in shown.stats.withIndex()) {
            val x = PAD + column * i
            text(this, "<bold>${figure.first}", x, y, faded(Theme.Text.argb, fade), VALUE)
            text(this, figure.second, x, y + lineHeight(VALUE), faded(Theme.Overlay0.argb, fade), LABEL)
        }
        y += lineHeight(VALUE) + lineHeight(LABEL) + 7f

        if (shown.bar) {
            val track = WIDTH - 2f * PAD
            roundedRectangle(PAD, y, track, BAR, faded(Theme.Surface0.alpha(0.70f), fade), CascadeGeometricRadius(BAR / 2f), matrix)
            val done = (track * bar).coerceIn(0f, track)
            if (done >= BAR) roundedRectangle(PAD, y, done, BAR, faded(shown.color, fade), CascadeGeometricRadius(BAR / 2f), matrix)
            y += BAR + 6f
        }

        if (!shown.detail.equals(shown.title, ignoreCase = true)) text(this, fit(shown.detail, SMALL), PAD, y, faded(Theme.Overlay0.argb, fade), SMALL)
    }

    private fun fit(text: String, size: Float): String = CascadeFonts.sans.truncate(text, size, WIDTH - 2f * PAD)

    private fun text(graphics: GuiGraphicsExtractor, text: String, x: Float, y: Float, color: Int, size: Float) {
        if (text.isEmpty()) return
        CascadeFonts.sans.extract(graphics, text.parse(), x, y, color, false, size, false)
    }

    private fun textRight(graphics: GuiGraphicsExtractor, text: String, right: Float, y: Float, color: Int, size: Float) {
        val component = text.parse()
        CascadeFonts.sans.extract(graphics, component, right - CascadeFonts.sans.width(component, size), y, color, false, size, false)
    }

    private fun withAlpha(argb: Int, alpha: Float): Int = ((alpha * 255f).roundToInt().coerceIn(0, 255) shl 24) or (argb and 0xFFFFFF)

    private fun faded(argb: Int, fade: Float): Int = if (fade >= 1f) argb else ((((argb ushr 24) * fade).roundToInt().coerceIn(0, 255)) shl 24) or (argb and 0xFFFFFF)
}
