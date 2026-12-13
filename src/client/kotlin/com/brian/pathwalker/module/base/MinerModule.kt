package com.brian.pathwalker.module.base

import com.brian.pathwalker.config.dsl.impl.category.ConfigCategory
import com.brian.pathwalker.event.impl.InputEvent
import com.brian.pathwalker.module.base.Links.linked
import com.brian.pathwalker.module.base.Links.linkedDecimal
import com.mojang.blaze3d.platform.InputConstants
import com.pathwalker.PathWalkerConfig
import com.pathwalker.mining.BlockKind
import com.pathwalker.mining.MiningEngine
import com.pathwalker.mining.MiningSettings
import foo.starred.kontext.abstraction.client.extension.client
import foo.starred.kontext.abstraction.gui.MinecraftGui

/**
 * A module on the mining engine (com.pathwalker.mining.MiningEngine), as the walking modules are on PathWalker. It gives
 * every miner the same page in the Mining tab: how to use it, a toggle key, a switch for each kind of block (from the
 * engine's own list), then Mining (quickest first, follow the vein, stop if moved) and View (turn speed, ping glide,
 * small flicks). The ON/OFF pill is its master switch; its toggle key starts and stops it.
 *
 * A new miner is a MiningEngine with its kinds of block (see MithrilMiner), a MiningSettings field in PathWalkerConfig,
 * PathWalkerClient.addMiner at start-up, and an object here naming them. docs/mining-engine.md has the steps.
 *
 * settings: where its settings are kept in PathWalkerConfig; miner: the engine (made at start-up, so asked for when needed).
 */
abstract class MinerModule(
    name: String,
    description: String,
    howToUse: String,
    toggleKeyDefault: Int,
    kinds: List<BlockKind>,
    private val settings: (PathWalkerConfig) -> MiningSettings,
    private val miner: () -> MiningEngine?,
    default: Boolean = true,
    category: ConfigCategory = ConfigCategory.MINING,
) : Module(name, description, category, default) {
    // One line: the GUI does not wrap it.
    private val _help by config.information("How to use", howToUse)
    private val toggleKey by config.keybind("Toggle key", toggleKeyDefault)
        .description("Turns the $name on and starts mining where you stand. Press it again to stop and turn it off. The Stop key (M) stops it too.")

    private val blocks by config.group("Blocks to mine")

    init {
        // A switch for each kind, keyed by its key (unique: they are made in a loop, not one property each).
        for (kind in kinds) {
            blocks.switch(kind.label(), kind.onByDefault())
                .description(kind.description())
                .linked({ settings(it).mines(kind) }, { c, v -> settings(c).mines(kind, v) })
                .unique(kind.key())
        }
    }

    private val mining by config.group("Mining")
    private val quickFirst by mining.switch("Quickest blocks first", true)
        .description("Mines the blocks that break quickest first, for the most blocks a minute. Off: whichever is the shortest turn away.")
        .linked({ settings(it).quickFirst }, { c, v -> settings(c).quickFirst = v })
    private val followVein by mining.switch("Follow the vein", true)
        .description("Prefers the block next to the one just mined, so it works along the vein instead of hopping around it.")
        .linked({ settings(it).followVein }, { c, v -> settings(c).followVein = v })
    private val stopIfMoved by mining.switch("Stop if moved", true)
        .description("Stops mining if you are moved away from where you started it (a teleport, a knockback).")
        .linked({ settings(it).stopIfMoved }, { c, v -> settings(c).stopIfMoved = v })

    private val view by config.group("View")
    private val turnSpeed by view.slider("Turn speed", 1.0, 0.5, 4.0, "x", double = true)
        .description("How fast it turns from block to block, times your own hand. 1 is as quick as you.")
        .linkedDecimal({ settings(it).turnSpeed }, { c, v -> settings(c).turnSpeed = v })
    private val pingGlide by view.switch("Ping glide", true)
        .description("Turns to the next block as the one being mined breaks on the server, instead of waiting to see it break. Learns how long each kind takes with your tool.")
        .linked({ settings(it).pingGlide }, { c, v -> settings(c).pingGlide = v })
    private val flicks by view.switch("Small flicks", false)
        .description("Small quick movements of the view while a block breaks. Off: the view holds still on the block.")
        .linked({ settings(it).flicks }, { c, v -> settings(c).flicks = v })

    private val show by config.group("Show")
    private val showTarget by show.switch("Block being mined", true)
        .description("Shows the block it is mining in blue.")
        .linked({ settings(it).showTarget }, { c, v -> settings(c).showTarget = v })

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

    /** The toggle key's name as the HUD shows it ("J"), or null when it is cleared. */
    fun keyName(): String? = toggleKey.takeIf { it != InputConstants.UNKNOWN }?.displayName?.string

    /** Mining: stop and turn off. Otherwise: turn on (if off) and start mining. */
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
}
