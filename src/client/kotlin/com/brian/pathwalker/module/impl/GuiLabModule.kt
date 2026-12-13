package com.brian.pathwalker.module.impl

import com.brian.pathwalker.config.dsl.impl.category.ConfigCategory
import com.brian.pathwalker.event.impl.TickEvent
import com.brian.pathwalker.module.base.Module
import com.mojang.blaze3d.platform.InputConstants
import com.voidclient.gui.engine.GuiGate
import com.voidclient.gui.lab.GuiLabClient
import foo.starred.kontext.abstraction.client.extension.client

/**
 * The Void menu's page for the GUI Lab (com.voidclient.gui.lab): opens the test panel and holds the engine's
 * settings. The engine and the lab are their own code, apart from PathWalker; this page only passes settings on.
 */
object GuiLabModule : Module(
    "GUI Lab",
    "Test bench for the Inventory and GUI Engine: chests, menus and pages built in your single-player world.",
    ConfigCategory.GENERAL,
    true
) {
    private val _help by config.information("How to use", "Open a single-player world, then Open GUI Lab (or /guilab).")
    private val _open by config.button("Open GUI Lab") { client.execute { GuiLabClient.openPanel() } }
        .description("The test panel: a button per test, the whole suite, pause and the emergency stop.")
    private val stopKey by config.keybind("Emergency stop key", InputConstants.KEY_END)
        .description("Stops the engine at once, on any screen. No click is sent after it.")
    private val pauseKey by config.keybind("Pause key", InputConstants.KEY_F8)
        .description("Holds the engine before its next click; press again to go on.")
    private val showPanel by config.switch("Show the panel", true)
        .description("The test panel beside menus while the engine works: screen, menu, items, action, state, expected and actual.")
    private val buyButton by config.switch("Buy button on menus", true)
        .description("A Buy button beside any menu holding the item below: it buys it that many times, each buy checked before the next. Press it again (or the stop key) to stop.")
    private val buyItem by config.input("Buy button item", "Beginner Mining Sack", "item name")
        .description("The item's name as the menu shows it.")
    private val buyTimes by config.slider("Buy button times", 3, 1, 64, "x")
        .description("How many to buy with one press.")
    private val anywhere by config.switch("Run on any server", true)
        .description("On: the engine clicks by itself on any server. Off: only in single-player and on the allowed servers below.")
    private val allowed by config.input("Allowed private servers", "localhost, 127.0.0.1", "host, host")
        .description("With Run on any server off: where the engine may click by itself besides single-player. Public networks are refused then.")

    private var lastAllowed = ""

    init {
        com.brian.pathwalker.event.core.on<TickEvent.Client.Start> {
            GuiLabClient.keys(stopKey.value, pauseKey.value)
            GuiLabClient.panelPinned(showPanel)
            GuiGate.anywhere(anywhere)
            com.voidclient.gui.tools.BuyButton.settings(buyButton, buyItem, buyTimes)
            if (allowed != lastAllowed) {
                lastAllowed = allowed
                GuiGate.allowList(allowed.split(',').map { it.trim() }.filter { it.isNotEmpty() })
            }
        }
    }
}
