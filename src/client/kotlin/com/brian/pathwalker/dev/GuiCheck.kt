package com.brian.pathwalker.dev

import com.brian.pathwalker.PathWalker
import com.brian.pathwalker.config.ConfigManager
import com.brian.pathwalker.config.dsl.impl.category.ConfigCategory
import com.brian.pathwalker.config.hud.ui.HudElementEditorUI
import com.brian.pathwalker.config.ui.ConfigUI
import com.brian.pathwalker.config.ui.ConfigUIPlace
import com.brian.pathwalker.config.ui.pages.main.ConfigCategories
import com.brian.pathwalker.config.ui.pages.module.ConfigModules
import com.brian.pathwalker.config.ui.pages.module.ConfigModulesNavigationState
import com.brian.pathwalker.module.impl.FailsafesModule
import com.brian.pathwalker.module.impl.MithrilMinerModule
import com.brian.pathwalker.module.impl.PathfindingModule
import com.brian.pathwalker.module.impl.RotationsModule
import com.brian.pathwalker.module.impl.SandMinerModule
import com.brian.pathwalker.module.impl.ThemeModule
import com.brian.pathwalker.config.theme.Theme
import com.pathwalker.PathWalkerClient
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.minecraft.client.Minecraft
import net.minecraft.client.Screenshot
import java.nio.file.Files
import kotlin.math.abs

/**
 * Test only, and only when PATHWALKER_GUI_CHECK is set (never in a player's game): opens the config GUI at the title
 * screen, screenshots its pages (screenshots/ in the game folder) and checks that what is set in it reaches Brian
 * Client's own settings and back, and that it opens where it was left, then quits. Its findings are the log's
 * "[gui-check]" lines. Each run leaves the GUI on Pathfinding with two groups open, scrolled down; with
 * PATHWALKER_GUI_CHECK=reopen the run checks it opens there, as a game started afresh would.
 */
object GuiCheck {
    private var tick = 0
    private val problems = mutableListOf<String>()
    private var walkBefore = 1.0
    private var aotvBefore = 2.0
    private var leftAt = 0

    fun init() {
        if (System.getenv("PATHWALKER_GUI_CHECK") == null) return
        ClientTickEvents.END_CLIENT_TICK.register { step(it) }
    }

    private val config get() = PathWalkerClient.navigation().config()

    private fun step(mc: Minecraft) {
        if (System.getenv("PATHWALKER_GUI_CHECK") == "failsafes") return failsafes(mc)
        if (System.getenv("PATHWALKER_GUI_CHECK") == "mithril") return mithril(mc)
        if (System.getenv("PATHWALKER_GUI_CHECK") == "pages") return pages(mc)
        // Well after the game has loaded: the ticks count from the first one, loading screen included.
        when (++tick - 300) {
            100 -> PathWalker.openGui()
            125 -> {
                // The page the game opened on, the first time since it started.
                PathWalker.LOGGER.info("[gui-check] opened on {} / {}, scrolled {}", ConfigCategories.active, ConfigModules.active?.key, ConfigUIPlace.scroll())
                if (System.getenv("PATHWALKER_GUI_CHECK") == "reopen") {
                    expectPage("after a restart", ConfigCategory.MOVEMENT, PathfindingModule.config.feature.key)
                    if (ConfigUIPlace.scroll() <= 0) problems += "after a restart: not scrolled down as it was left"
                    shot(mc, "reopened-after-restart")
                }
            }
            130 -> ConfigModulesNavigationState.navigate(ConfigCategory.GENERAL, null)
            140 -> shot(mc, "general")
            145 -> {
                ConfigManager.update("pathfinding.expandable_teleport", false)
                ConfigManager.update("pathfinding.expandable_walking", false)
            }
            150 -> ConfigModulesNavigationState.navigate(ConfigCategory.MOVEMENT, PathfindingModule.config.feature)
            170 -> shot(mc, "pathfinding")
            180 -> {
                // The same page with its first two groups opened, then shut again as they were.
                ConfigManager.update("pathfinding.expandable_teleport", true)
                ConfigManager.update("pathfinding.expandable_walking", true)
                ConfigUI.rebuild()
            }
            190 -> shot(mc, "pathfinding-open")
            200 -> {
                ConfigManager.update("pathfinding.expandable_teleport", false)
                ConfigManager.update("pathfinding.expandable_walking", false)
                ConfigModulesNavigationState.navigate(ConfigCategory.GENERAL, RotationsModule.config.feature)
            }
            240 -> shot(mc, "rotations")
            250 -> {
                // A slider moved in the GUI reaches the settings the walker and the pilot read, at once.
                walkBefore = config.walkTurnSpeed
                aotvBefore = config.aotvTurnSpeed
                ConfigManager.update("rotations.walkSpeed", 1.5)
                ConfigManager.update("rotations.aotvSpeed", 1.25)
                expect("walking turn speed set from the GUI", config.walkTurnSpeed, 1.5)
                expect("AOTV turn speed set from the GUI", config.aotvTurnSpeed, 1.25)
                mc.gui.setScreen(null)
            }
            260 -> {
                // Closing the GUI kept them in config/pathwalker.json.
                val file = mc.gameDirectory.toPath().resolve("config/pathwalker.json")
                val text = if (Files.exists(file)) Files.readString(file) else ""
                if (!Regex("\"walkTurnSpeed\":\\s*1\\.5").containsMatchIn(text)) problems += "walkTurnSpeed 1.5 was not kept in $file"
                if (!Regex("\"aotvTurnSpeed\":\\s*1\\.25").containsMatchIn(text)) problems += "aotvTurnSpeed 1.25 was not kept in $file"
                // A setting changed elsewhere (the route screen, N) shows when the GUI is opened again.
                config.walkTurnSpeed = 0.75
                PathWalker.openGui()
                expect("walking turn speed shown after the route screen changed it", (ConfigManager.get("rotations.walkSpeed") as Number).toDouble(), 0.75)
                // ...and it opened on the page it was closed on.
                expectPage("reopened after the speeds were set", ConfigCategory.GENERAL, RotationsModule.config.feature.key)
            }
            270 -> {
                // Pathfinding's ON/OFF is the master switch.
                ConfigManager.update("pathfinding", false)
                if (PathWalkerClient.pathfindingOn()) problems += "Pathfinding OFF left pathfinding on"
                ConfigManager.update("pathfinding", true)
                if (!PathWalkerClient.pathfindingOn()) problems += "Pathfinding ON left pathfinding off"
                // Put back what the dev game had.
                ConfigManager.update("rotations.walkSpeed", walkBefore)
                ConfigManager.update("rotations.aotvSpeed", aotvBefore)
            }
            280 -> {
                // Opens where it was left: Pathfinding's settings, two groups open, scrolled down.
                ConfigModulesNavigationState.navigate(ConfigCategory.MOVEMENT, PathfindingModule.config.feature)
                ConfigManager.update("pathfinding.expandable_teleport", true)
                ConfigManager.update("pathfinding.expandable_walking", true)
                ConfigUI.rebuild()
            }
            285 -> ConfigUIPlace.scrollTo(90)
            290 -> {
                leftAt = ConfigUIPlace.scroll()
                if (leftAt <= 0) problems += "the settings could not be scrolled down for the reopen check"
                shot(mc, "left-here")
                mc.gui.setScreen(null)
            }
            295 -> PathWalker.openGui()
            300 -> {
                expectPage("reopened", ConfigCategory.MOVEMENT, PathfindingModule.config.feature.key)
                expect("reopened scrolled as left", ConfigUIPlace.scroll().toDouble(), leftAt.toDouble())
                if (ConfigManager.get("pathfinding.expandable_walking") != true) problems += "reopened with the walking group shut"
                // A rebuild (a setting changed elsewhere, a new theme) keeps the place too.
                ConfigUI.rebuild()
            }
            305 -> {
                expect("scrolled as left after a rebuild", ConfigUIPlace.scroll().toDouble(), leftAt.toDouble())
                shot(mc, "reopened")
                mc.gui.setScreen(null)
            }
            306 -> {
                // The Display group, where the trip status HUD is switched and moved.
                ConfigManager.update("pathfinding.expandable_display", true)
                PathWalker.openGui()
                ConfigUI.rebuild()
                ConfigUIPlace.scrollTo(10_000)
            }
            309 -> {
                shot(mc, "display-group")
                mc.gui.setScreen(null)
                ConfigManager.update("pathfinding.expandable_display", false)
            }
            311 -> mc.gui.setScreen(HudElementEditorUI)
            314 -> shot(mc, "hud-editor")
            315 -> {
                // The Sand Miner's page, with its toggle key setting.
                mc.gui.setScreen(null)
                PathWalker.openGui()
                ConfigModulesNavigationState.navigate(ConfigCategory.MINING, SandMinerModule.config.feature)
            }
            316 -> shot(mc, "sand-miner")
            317 -> {
                // ...and with its groups open, top and bottom.
                for (g in listOf("loops", "view")) ConfigManager.update("sandMiner.expandable_$g", true)
                ConfigUI.rebuild()
            }
            319 -> shot(mc, "sand-miner-open")
            320 -> ConfigUIPlace.scrollTo(10_000)
            322 -> shot(mc, "sand-miner-open-bottom")
            323 -> {
                // The red reset button at the bottom puts a changed setting back.
                ConfigManager.update("sandMiner.loopMax", 22.0)
                if (config.sand.loopMax != 22.0) problems += "the largest loop was not set to 22 for the reset check (${config.sand.loopMax})"
                com.brian.pathwalker.config.ui.pages.module.ConfigModuleSettingsPage.resetDefaults(SandMinerModule.config.feature)
                expect("largest loop put back by Reset to defaults", config.sand.loopMax, 30.0)
                for (g in listOf("loops", "view")) ConfigManager.update("sandMiner.expandable_$g", false)
                ConfigUIPlace.scrollTo(0)
            }
            324 -> {
                // Void's own themes, one after the other on the Theme page (the first is the default).
                mc.gui.setScreen(null)
                PathWalker.openGui()
                ConfigModulesNavigationState.navigate(ConfigCategory.GENERAL, ThemeModule.config.feature)
            }
            in 327..362 -> {
                val at = tick - 300 - 327
                if (at % 6 == 0) ConfigManager.update("theme.palette", at / 6)
                if (at % 6 == 4) shot(mc, "theme-${Theme.current.name}")
            }
            364 -> {
                ConfigManager.update("theme.palette", 0)
                if (Theme.current.name != "Void") problems += "the default theme is ${Theme.current.name}, not Void"
                // The QOL tab, with Auto Sprint in it.
                ConfigModulesNavigationState.navigate(ConfigCategory.MOVEMENT, com.brian.pathwalker.module.impl.AutoSprintModule.config.feature)
            }
            366 -> shot(mc, "qol")
            367 -> ConfigModulesNavigationState.navigate(ConfigCategory.VISUALS, com.brian.pathwalker.module.impl.qol.ZoomModule.config.feature)
            369 -> shot(mc, "qol-zoom")
            370 -> ConfigModulesNavigationState.navigate(ConfigCategory.VISUALS, com.brian.pathwalker.module.impl.qol.FireOverlayModule.config.feature)
            372 -> shot(mc, "qol-fire")
            373 -> ConfigModulesNavigationState.navigate(ConfigCategory.QOL, com.brian.pathwalker.module.impl.qol.PickupLogModule.config.feature)
            375 -> shot(mc, "qol-pickup")
            376 -> ConfigModulesNavigationState.navigate(ConfigCategory.QOL, com.brian.pathwalker.module.impl.qol.DurabilityWarningModule.config.feature)
            378 -> shot(mc, "qol-durability")
            379 -> {
                // Auto Sprint: on, walking forward with the GUI shut, the sprint key goes down and the player sprints.
                ConfigModulesNavigationState.navigate(ConfigCategory.MOVEMENT, PathfindingModule.config.feature)
                mc.gui.setScreen(null)
                com.brian.pathwalker.module.impl.AutoSprintModule.observable.value = true
                mc.options.keyUp.setDown(true)
            }
            380 -> {}
            in 381..390 -> {}
            391 -> {
                val p = mc.player
                if (p != null && (!com.brian.pathwalker.module.impl.AutoSprintModule.holdingNow || !mc.options.keySprint.isDown)) problems += "Auto Sprint did not hold the sprint key while walking forward"
                PathWalker.LOGGER.info("[gui-check] auto sprint: key held {}, sprinting {}", mc.options.keySprint.isDown, p?.isSprinting)
                mc.options.keyUp.setDown(false)
            }
            393 -> {
                if (mc.options.keySprint.isDown) problems += "Auto Sprint left the sprint key down after walking stopped"
                com.brian.pathwalker.module.impl.AutoSprintModule.observable.value = false
                PathWalker.openGui()
                ConfigModulesNavigationState.navigate(ConfigCategory.MOVEMENT, PathfindingModule.config.feature)
            }
            396 -> {
                mc.gui.setScreen(null)
                // What a restart opens on is in the config file.
                val file = mc.gameDirectory.toPath().resolve("config/pathwalker/config.json")
                ConfigManager.save(true)
                val text = if (Files.exists(file)) Files.readString(file) else ""
                if (!text.contains("\"gui.category\": \"PATHFINDING\"")) problems += "the page left was not kept in $file"
                if (!Regex("\"pathfinding.expandable_walking\":\\s*true").containsMatchIn(text)) problems += "the open groups were not kept in $file"
                expect("walking turn speed put back", config.walkTurnSpeed, walkBefore)
                PathWalker.LOGGER.info("[gui-check] RESULT {}", if (problems.isEmpty()) "all checks passed" else "${problems.size} problem(s): ${problems.joinToString("; ")}")
                mc.stop()
            }
        }
    }

    /** PATHWALKER_GUI_CHECK=failsafes: only the Failsafes module's page, top and scrolled down, then quits. */
    private fun failsafes(mc: Minecraft) {
        when (++tick - 300) {
            100 -> PathWalker.openGui()
            110 -> ConfigModulesNavigationState.navigate(ConfigCategory.GENERAL, FailsafesModule.config.feature)
            130 -> shot(mc, "failsafes")
            135 -> ConfigUIPlace.scrollTo(10000)
            150 -> shot(mc, "failsafes-lower")
            160 -> mc.stop()
        }
    }

    /** PATHWALKER_GUI_CHECK=mithril: only the Mithril Miner module's page, top and scrolled down, then quits. */
    /** PATHWALKER_GUI_CHECK=pages: every tab, then every module page, screenshotted (to look at the layout). */
    private val pageList by lazy {
        ConfigCategory.entries.flatMap { category ->
            listOf(category to null) + (ConfigManager.features[category] ?: emptyList()).map { category to it }
        }
    }

    private fun pages(mc: Minecraft) {
        val t = ++tick - 300
        if (t == 100) PathWalker.openGui()
        if (t < 110 || (t - 110) % 15 != 0 && (t - 110) % 15 != 12) return
        val i = (t - 110) / 15
        if (i >= pageList.size) { mc.stop(); return }
        val (category, feature) = pageList[i]
        if ((t - 110) % 15 == 0) ConfigModulesNavigationState.navigate(category, feature)
        else shot(mc, "page-" + String.format("%02d", i) + "-" + category.name.lowercase() + (feature?.let { "-" + it.key } ?: ""))
    }

    private fun mithril(mc: Minecraft) {
        when (++tick - 300) {
            90 -> MithrilMinerModule.config.feature.options.filterIsInstance<com.brian.pathwalker.config.data.impl.ConfigGroupElementData>().forEach { ConfigManager.update(it.key, true) }
            100 -> PathWalker.openGui()
            110 -> ConfigModulesNavigationState.navigate(ConfigCategory.MINING, MithrilMinerModule.config.feature)
            130 -> shot(mc, "mithril")
            135 -> ConfigUIPlace.scrollTo(10000)
            150 -> shot(mc, "mithril-lower")
            160 -> mc.stop()
        }
    }

    private fun expectPage(what: String, category: ConfigCategory, module: String?) {
        val got = "${ConfigCategories.active} / ${ConfigModules.active?.key}"
        val wanted = "$category / $module"
        if (got != wanted) problems += "$what: on $got, wanted $wanted"
        PathWalker.LOGGER.info("[gui-check] {}: on {} (wanted {})", what, got, wanted)
    }

    private fun expect(what: String, got: Double, wanted: Double) {
        if (abs(got - wanted) > 1.0E-6) problems += "$what: $got, wanted $wanted"
        PathWalker.LOGGER.info("[gui-check] {}: {} (wanted {})", what, got, wanted)
    }

    private fun shot(mc: Minecraft, name: String) {
        // Saved under screenshots/ with the time as its name; the log line says which page it was.
        PathWalker.LOGGER.info("[gui-check] screenshot {}", name)
        Screenshot.grab(mc, false)
    }
}
