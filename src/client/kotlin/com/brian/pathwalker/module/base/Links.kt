package com.brian.pathwalker.module.base

import com.brian.pathwalker.config.ConfigManager
import com.brian.pathwalker.config.dsl.impl.builders.option.ConfigOptionBuilder
import com.brian.pathwalker.config.ui.ConfigUI
import com.pathwalker.PathWalkerClient
import com.pathwalker.PathWalkerConfig
import foo.starred.kontext.abstraction.gui.MinecraftGui
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import kotlin.math.abs

/**
 * Ties GUI options to settings Brian Client keeps elsewhere: PathWalkerConfig (config/pathwalker.json) and the hand's
 * settings file (config/pathwalker-hand/settings.json, the hand trainer's too). Those stay the settings the mod reads,
 * and the route screen (N) sets them as well; the GUI's own copy in config/pathwalker/config.json only follows them.
 *
 * Whenever the GUI is opened it is shown what they are now ([pullAll]). What is set in it is written to them at once,
 * so it counts from the next tick, and kept on disk when the GUI is closed: once, not at every step of a slider.
 */
object Links {
    private class Link(val key: String, val read: () -> Any, val same: (Any, Any) -> Boolean, val write: (Any) -> Unit, val hand: Boolean)

    private val links = mutableListOf<Link>()
    private var pulling = false
    private var configUnkept = false
    private var handUnkept = false

    private val config: PathWalkerConfig
        get() = PathWalkerClient.navigation().config()

    init {
        // Kept when the GUI is no longer the screen, however it was left.
        ClientTickEvents.END_CLIENT_TICK.register { if (MinecraftGui.screen !== ConfigUI) keep() }
        ClientLifecycleEvents.CLIENT_STOPPING.register { keep() }
    }

    /** A switch showing a PathWalkerConfig setting. */
    fun ConfigOptionBuilder<Boolean>.linked(read: (PathWalkerConfig) -> Boolean, write: (PathWalkerConfig, Boolean) -> Unit) =
        link(this, { read(config) }, { a, b -> a == b }, { write(config, it as Boolean) }, false)

    /** A slider of decimals showing a PathWalkerConfig setting. */
    fun ConfigOptionBuilder<Double>.linkedDecimal(read: (PathWalkerConfig) -> Double, write: (PathWalkerConfig, Double) -> Unit) =
        link(this, { read(config) }, { a, b -> abs((a as Number).toDouble() - (b as Number).toDouble()) < 1.0E-6 }, { write(config, (it as Number).toDouble()) }, false)

    /** A slider of whole numbers showing a PathWalkerConfig setting. */
    fun ConfigOptionBuilder<Int>.linkedWhole(read: (PathWalkerConfig) -> Int, write: (PathWalkerConfig, Int) -> Unit) =
        link(this, { read(config) }, { a, b -> (a as Number).toInt() == (b as Number).toInt() }, { write(config, (it as Number).toInt()) }, false)

    /** A slider of decimals showing one of the hand's settings. */
    fun ConfigOptionBuilder<Double>.linkedHand(read: () -> Double, write: (Double) -> Unit) =
        link(this, read, { a, b -> abs((a as Number).toDouble() - (b as Number).toDouble()) < 1.0E-6 }, { write((it as Number).toDouble()) }, true)

    private fun <T> link(option: ConfigOptionBuilder<T>, read: () -> Any, same: (Any, Any) -> Boolean, write: (Any) -> Unit, hand: Boolean): ConfigOptionBuilder<T> {
        return option.resolve { built ->
            val link = Link(built.key, read, same, write, hand)
            links += link
            pull(link)
            ConfigManager.observe(link.key) { value ->
                if (pulling || same(value, link.read())) return@observe
                link.write(value)
                if (link.hand) handUnkept = true else configUnkept = true
            }
        }
    }

    /** Shows what every linked setting is now. Returns whether any was not what the GUI had. */
    fun pullAll(): Boolean {
        var changed = false
        for (link in links) changed = pull(link) || changed
        return changed
    }

    private fun pull(link: Link): Boolean {
        val now = link.read()
        val shown = ConfigManager.get(link.key)
        if (shown != null && link.same(shown, now)) return false
        pulling = true
        try {
            ConfigManager.update(link.key, now)
        } finally {
            pulling = false
        }
        return true
    }

    /** Writes what was changed in the GUI to disk. */
    fun keep() {
        if (configUnkept) {
            configUnkept = false
            config.save()
        }
        if (handUnkept) {
            handUnkept = false
            PathWalkerClient.hand().keep()
        }
    }
}
