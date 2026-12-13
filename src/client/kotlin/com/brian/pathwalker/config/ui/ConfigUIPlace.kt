package com.brian.pathwalker.config.ui

import com.brian.pathwalker.PathWalker
import com.brian.pathwalker.config.ConfigManager
import com.brian.pathwalker.config.dsl.impl.category.ConfigCategory
import com.brian.pathwalker.config.ui.pages.main.ConfigCategories
import com.brian.pathwalker.config.ui.pages.module.ConfigModules
import foo.starred.cascade.primitives.impl.ScrollablePrimitive
import foo.starred.kontext.abstraction.gui.MinecraftGui
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import java.lang.reflect.Field

/**
 * Where the GUI was left: its category, the module whose settings were open and how far down they were scrolled.
 * Kept with the GUI's settings (config/pathwalker/config.json), so the GUI opens there again, after a restart too.
 * Which groups were open is kept by the groups themselves (ConfigFeatureData.all).
 */
object ConfigUIPlace {
    private const val CATEGORY = "gui.category"
    private const val MODULE = "gui.module"
    private const val SCROLL = "gui.scroll"

    /** A scroll to put back once the page has been laid out: until then the GUI library holds it at the top. */
    private var pending: Int? = null
    private var waited = 0

    // The GUI library has no way to set a scroll but the mouse wheel; its field is set directly.
    private val scrollField: Field? = runCatching { ScrollablePrimitive::class.java.getDeclaredField("scroll").apply { isAccessible = true } }
        .onFailure { PathWalker.LOGGER.warn("The GUI's scroll can't be put back: {}", it.toString()) }
        .getOrNull()

    /** Before the GUI is first built and after the modules are registered: the GUI is built on the page left. */
    fun init() {
        ConfigManager.loose += listOf(CATEGORY, MODULE, SCROLL)
        ClientTickEvents.END_CLIENT_TICK.register { tick() }

        val category = (ConfigManager.get(CATEGORY) as? String)?.let { name -> ConfigCategory.entries.firstOrNull { it.name == name } } ?: return
        val module = (ConfigManager.get(MODULE) as? String)?.let { key -> ConfigManager.features[category]?.firstOrNull { it.key == key } }
        ConfigCategories.active = category
        ConfigModules.active = module
        if (module != null) scrollTo((ConfigManager.get(SCROLL) as? Number)?.toInt() ?: 0)
    }

    /** Notes the page now open; on every change of page. */
    fun remember() {
        ConfigManager.update(CATEGORY, ConfigCategories.active.name)
        ConfigManager.update(MODULE, ConfigModules.active?.key ?: "")
    }

    /** Notes the page and how far down it is; when the GUI closes. */
    fun rememberAll() {
        remember()
        ConfigManager.update(SCROLL, pending ?: scroll())
    }

    /** How far down the settings column is scrolled now. */
    fun scroll(): Int = ConfigUI.right.scroll

    /** Runs [rebuild], which builds the columns afresh, and puts the settings column back as far down as it was. */
    fun keepingScroll(rebuild: () -> Unit) {
        val was = pending ?: scroll()
        rebuild()
        scrollTo(was)
    }

    /** Scrolls the settings column there once it has been laid out (straight away if it already has). */
    fun scrollTo(value: Int) {
        pending = value.takeIf { it > 0 }
        waited = 0
    }

    private fun tick() {
        val wanted = pending ?: return
        if (MinecraftGui.screen !== ConfigUI) return
        val right = ConfigUI.right
        if (right.maxScroll > 0) {
            scrollField?.setInt(right, wanted.coerceAtMost(right.maxScroll))
            pending = null
        } else if (++waited > 10) {
            // The page fits without scrolling (or no longer runs that far): nothing to put back.
            pending = null
        }
    }
}
