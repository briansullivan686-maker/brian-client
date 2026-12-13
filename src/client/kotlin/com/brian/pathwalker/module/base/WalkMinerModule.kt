package com.brian.pathwalker.module.base

import com.brian.pathwalker.config.dsl.impl.category.ConfigCategory
import com.brian.pathwalker.event.impl.InputEvent
import com.brian.pathwalker.module.base.Links.linked
import com.brian.pathwalker.module.base.Links.linkedDecimal
import com.brian.pathwalker.module.base.Links.linkedWhole
import com.mojang.blaze3d.platform.InputConstants
import com.pathwalker.PathWalkerConfig
import com.pathwalker.mining.WalkBreakEngine
import com.pathwalker.mining.WalkSettings
import foo.starred.kontext.abstraction.client.extension.client
import foo.starred.kontext.abstraction.gui.MinecraftGui

/**
 * A module on the walk-and-break engine (com.pathwalker.mining.WalkBreakEngine): PathWalker walks loops over a field with
 * the tool on the ground ahead. It gives every walking miner the same page in the Mining tab: how to use it, a toggle
 * key, then Loops (sizes, direction, plan ahead, area) and View (look-down angle, unsteadiness, dug blocks, area outline).
 * The ON/OFF pill is its master switch; its toggle key starts and stops it.
 *
 * A new walking miner is a WalkBreakEngine with its blocks and tool (see SandMiner), a WalkSettings field in
 * PathWalkerConfig, its start in PathWalkerClient, and an object here naming them. docs/walk-break-engine.md has the steps.
 *
 * what: the field's name in the menu ("sand"); settings: where its settings are kept in PathWalkerConfig; miner: the
 * engine (made at start-up, so asked for when needed).
 */
abstract class WalkMinerModule(
    name: String,
    description: String,
    howToUse: String,
    toggleKeyDefault: Int,
    what: String,
    private val settings: (PathWalkerConfig) -> WalkSettings,
    private val miner: () -> WalkBreakEngine?,
    default: Boolean = true,
    category: ConfigCategory = ConfigCategory.MINING,
) : Module(name, description, category, default) {
    // One line: the GUI does not wrap it.
    private val _help by config.information("How to use", howToUse)
    private val toggleKey by config.keybind("Toggle key", toggleKeyDefault)
        .description("Turns the $name on and starts digging where you stand. Press it again to stop and turn it off. The Stop key (M) stops it too.")

    private val loops by config.group("Loops")
    private val loopMin by loops.slider("Smallest loop", 12.0, 4.0, 24.0, "blocks", double = true)
        .description("The tightest loop it walks, as a radius. Each loop is some size between this and the largest.")
        .linkedDecimal({ settings(it).loopMin }, { c, v -> settings(c).loopMin = v })
    private val loopMax by loops.slider("Largest loop", 30.0, 8.0, 48.0, "blocks", double = true)
        .description("The widest loop it walks, as a radius.")
        .linkedDecimal({ settings(it).loopMax }, { c, v -> settings(c).loopMax = v })
    private val reverse by loops.switch("Change direction", true)
        .description("Now and then a loop goes round the other way. Off: it keeps to the way it started.")
        .linked({ settings(it).reverse }, { c, v -> settings(c).reverse = v })
    private val ahead by loops.slider("Plan ahead", 50.0, 20.0, 80.0, "blocks", double = true)
        .description("How far ahead of you the route is laid out. Further means wider, earlier turns at the edges of the $what.")
        .linkedDecimal({ settings(it).ahead }, { c, v -> settings(c).ahead = v })

    private val area by loops.selector("Mining area", listOf("Starting level", "Lower level", "Both levels"), 0)
        .description("Starting level: the $what you stand on, never a jump. Lower level: the $what a block below; it walks down to it first. Both levels: all of it, with a jump up at most every 30 seconds.")
        .linkedWhole({ settings(it).area }, { c, v -> settings(c).area = v })

    private val view by config.group("View")
    private val pitch by view.slider("Look-down angle", 41.0, 25.0, 70.0, "°", double = true)
        .description("How far down it looks while digging. It wanders a few degrees about this, as a hand does.")
        .linkedDecimal({ settings(it).pitch }, { c, v -> settings(c).pitch = v })
    private val wobble by view.slider("Hand unsteadiness", 2.0, 0.0, 5.0, "°", double = true)
        .description("How much the view wanders left, right, up and down as it goes, so it never holds dead still. 0 holds it steady.")
        .linkedDecimal({ settings(it).viewWobble }, { c, v -> settings(c).viewWobble = v })
    private val showMined by view.switch("Show dug $what", true)
        .description("Outlines dug $what in red until it comes back, so you can see where a loop comes round too soon.")
        .linked({ settings(it).showMined }, { c, v -> settings(c).showMined = v })
    private val showArea by view.switch("Show mining area", true)
        .description("Outlines the $what it mapped out when it started, the area it keeps to: a dark smoky edge on the ground.")
        .linked({ settings(it).showArea }, { c, v -> settings(c).showArea = v })

    init {
        miner()?.setOn(enabled)
        observable.observe { on -> miner()?.setOn(on) }
        // Not the module's own on(): that only listens while the module is on, and this key also turns it on.
        com.brian.pathwalker.event.core.on<InputEvent.Keyboard.Press> {
            if (MinecraftGui.screen != null) return@on
            val key = toggleKey
            if (key == InputConstants.UNKNOWN || keyEvent.key() != key.value) return@on
            client.execute { toggle() }
        }
    }

    /** Digging: stop and turn off. Otherwise: turn on (if off) and start digging. */
    private fun toggle() {
        val miner = miner() ?: return
        if (enabled && miner.isMining) {
            miner.stop("Stopped")
            observable.value = false
        } else {
            if (!enabled) observable.value = true
            miner.start()
        }
    }

    /** The toggle key's name as the HUD shows it ("K"), or null when it is cleared. */
    fun keyName(): String? = toggleKey.takeIf { it != InputConstants.UNKNOWN }?.displayName?.string
}
