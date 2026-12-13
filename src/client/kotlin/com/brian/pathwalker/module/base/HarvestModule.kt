package com.brian.pathwalker.module.base

import com.brian.pathwalker.config.dsl.impl.category.ConfigCategory
import com.brian.pathwalker.event.impl.InputEvent
import com.brian.pathwalker.module.base.Links.linked
import com.brian.pathwalker.module.base.Links.linkedDecimal
import com.mojang.blaze3d.platform.InputConstants
import com.pathwalker.PathWalkerConfig
import com.pathwalker.mining.HarvestEngine
import com.pathwalker.mining.HarvestSettings
import com.pathwalker.mining.WalkKind
import foo.starred.kontext.abstraction.client.extension.client
import foo.starred.kontext.abstraction.gui.MinecraftGui

/**
 * A module on the harvest engine (com.pathwalker.mining.HarvestEngine): a step, then the view swept across what is ahead
 * with the click held, the next step; as the user farms. Every harvest module gets the same page in the Mining tab: how
 * to use it, a toggle key, a switch per kind of block, then Harvesting (sweep, look-down angle, hand speed, step) and the
 * broken blocks outline. The ON/OFF pill is its master switch; its toggle key starts and stops it.
 *
 * what: the field's name in the menu ("crops"); settings: where its settings are kept in PathWalkerConfig; miner: the
 * engine (made at start-up, so asked for when needed); kinds: a switch each.
 */
abstract class HarvestModule(
    name: String,
    description: String,
    howToUse: String,
    toggleKeyDefault: Int,
    what: String,
    private val settings: (PathWalkerConfig) -> HarvestSettings,
    private val miner: () -> HarvestEngine?,
    kinds: List<WalkKind>,
    default: Boolean = true,
    category: ConfigCategory = ConfigCategory.MINING,
) : Module(name, description, category, default) {
    // One line: the GUI does not wrap it.
    private val _help by config.information("How to use", howToUse)
    private val toggleKey by config.keybind("Toggle key", toggleKeyDefault)
        .description("Turns $name on and starts where you stand. Press it again to stop and turn it off. The Stop key (M) stops it too.")

    private val blocks by config.group("Blocks to break")

    init {
        // A switch for each kind, keyed by its key (unique: they are made in a loop, not one property each).
        for (kind in kinds) {
            blocks.switch(kind.label(), kind.onByDefault())
                .description(kind.description())
                .linked({ settings(it).mines(kind) }, { c, v -> settings(c).mines(kind, v) })
                .unique(kind.key())
        }
    }

    private val harvesting by config.group("Harvesting")
    private val sweep by harvesting.slider("Sweep", 50.0, 15.0, 80.0, "°", double = true)
        .description("How far each sweep of the view goes either side of the way it is heading.")
        .linkedDecimal({ settings(it).sweep }, { c, v -> settings(c).sweep = v })
    private val pitch by harvesting.slider("Look-down angle", 17.0, 5.0, 50.0, "°", double = true)
        .description("How far down it looks as it sweeps. Yours is about 17: over the $what ahead.")
        .linkedDecimal({ settings(it).pitch }, { c, v -> settings(c).pitch = v })
    private val turnSpeed by harvesting.slider("Hand speed", 1.0, 0.5, 2.0, "x", double = true)
        .description("How fast each sweep goes, times your own hand.")
        .linkedDecimal({ settings(it).turnSpeed }, { c, v -> settings(c).turnSpeed = v })
    private val step by harvesting.slider("Step", 1.3, 0.6, 3.0, "blocks", double = true)
        .description("How far it walks between sweeps.")
        .linkedDecimal({ settings(it).step }, { c, v -> settings(c).step = v })
    private val visuals by config.group("Visuals")
    private val showField by visuals.switch("Show field", true)
        .description("Draws the edge of the field it stays in as a low wall.")
        .linked({ settings(it).showField }, { c, v -> settings(c).showField = v })
    private val showTargets by visuals.switch("Show targets", true)
        .description("Outlines in gold the $what each sweep is aimed at, and rings the spot where the next step lands.")
        .linked({ settings(it).showTargets }, { c, v -> settings(c).showTargets = v })
    private val showMined by visuals.switch("Show broken $what", false)
        .description("Outlines broken $what in red until they grow back.")
        .linked({ settings(it).showMined }, { c, v -> settings(c).showMined = v })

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

    /** Going: stop and turn off. Otherwise: turn on (if off) and start. */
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

    /** The toggle key's name as the HUD shows it ("O"), or null when it is cleared. */
    fun keyName(): String? = toggleKey.takeIf { it != InputConstants.UNKNOWN }?.displayName?.string
}
