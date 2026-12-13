package com.brian.pathwalker.module.impl

import com.brian.pathwalker.config.ConfigManager
import com.brian.pathwalker.config.dsl.impl.category.ConfigCategory
import com.brian.pathwalker.config.theme.Theme
import com.brian.pathwalker.config.ui.ConfigUI
import com.brian.pathwalker.module.base.Module
import foo.starred.kontext.abstraction.client.extension.client

/**
 * GUI appearance. The selected theme always applies; the module's ON/OFF pill
 * has no effect here. Changes redraw the open GUI straight away.
 */
object ThemeModule : Module(
    "Theme",
    "Colour theme for the GUI and HUD editor.",
    ConfigCategory.GENERAL,
    default = true
) {
    private val palette by config.selector("Theme", Theme.palettes.map { it.name }, 0)
        .description("Void is the default. The first six are Void's own.")
    private val customAccent by config.switch("Custom Accent").description("Replace the theme's accent colour.")
    private val accentColor by config.colorPicker("Accent Color", Theme.palettes[0].lavender)

    /** Set once the GUI exists; before that, theme changes only update [Theme]. */
    @Volatile
    var ready: Boolean = false

    init {
        applyTheme()
        for (name in listOf("palette", "customAccent", "accentColor")) {
            ConfigManager.observe("$_key.$name") { applyTheme() }
        }
    }

    private fun applyTheme() {
        val changed = Theme.set(palette, if (customAccent) accentColor else null)
        if (changed && ready) client.execute { ConfigUI.rebuild() }
    }
}
