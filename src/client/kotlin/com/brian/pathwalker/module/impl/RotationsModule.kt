package com.brian.pathwalker.module.impl

import com.brian.pathwalker.config.dsl.impl.category.ConfigCategory
import com.brian.pathwalker.module.base.Links.linkedDecimal
import com.brian.pathwalker.module.base.Links.linkedHand
import com.brian.pathwalker.module.base.Links.linkedWhole
import com.brian.pathwalker.module.base.Module
import com.pathwalker.PathWalkerClient

/**
 * How Brian Client turns the view. Walking turns with its own camera (com.pathwalker.movement.CameraController);
 * teleporting turns with the model of the player's own hand (com.pathwalker.view.Hand). Speeds are multipliers from
 * 0.5 to 2, as the hand trainer's are. The ON/OFF pill has no effect: travel can't happen without turning.
 */
object RotationsModule : Module(
    "Rotations",
    "How fast and how tidily the view turns, walking and teleporting. Always applies; ON/OFF has no effect here.",
    ConfigCategory.GENERAL,
    default = true
) {
    // One line: the GUI does not wrap it.
    private val _help by config.information("Speeds", "1.00x normal, 2.00x twice as fast, 0.50x half.")

    private val style by config.selector("Rotation style", listOf("Human", "Bezier curves", "Linear"), 0)
        .description("Human: your own hand's turns teleporting, an eased camera walking. Bezier curves: eased in and out along a curve. Linear: one steady rate, straight there.")
        .linkedWhole({ it.rotationStyle }, { c, v -> c.rotationStyle = v })
    private val walkSpeed by config.slider("Walking turn speed", 1.0, 0.5, 2.0, "x", double = true)
        .description("How fast the view comes round when walking. The walker goes where the view points, so slower takes corners wider.")
        .linkedDecimal({ it.walkTurnSpeed }, { c, v -> c.walkTurnSpeed = v })
    private val miningSpeed by config.slider("Mining turn speed", 0.6, 0.5, 2.0, "x", double = true)
        .description("How fast the view comes round while a mining module runs (Sand Miner). Lower is smoother and takes curves wider.")
        .linkedDecimal({ it.miningTurnSpeed }, { c, v -> c.miningTurnSpeed = v })
    private val viewDrift by config.slider("Walking view drift", 1.0, 0.0, 6.0, "°", double = true)
        .description("With Walk like a person (Pathfinding): how far the view wanders about its heading while walking. 0: held steady.")
        .linkedDecimal({ it.viewDrift }, { c, v -> c.viewDrift = v })
    private val aotvSpeed by config.slider("AOTV turn speed", 4.0, 0.5, 4.0, "x", double = true)
        .description("How fast your hand model turns and clicks when teleporting. You fall while it turns, so slower drops further between clicks.")
        .linkedDecimal({ it.aotvTurnSpeed }, { c, v -> c.aotvTurnSpeed = v })
    private val smoothness by config.slider("Turn smoothness", 1.0, 0.5, 2.0, "x", double = true)
        .description("How tidy your hand model's turns are. 0.50x: your hand as it is. 1.00x: overshoots half the size. 2.00x: a quarter. Same as the trainer's /hand smooth.")
        .linkedHand({ PathWalkerClient.hand().keptSmoothness() }, { PathWalkerClient.hand().smoothness(it) })
    private val walkLimit by config.slider("Walking turn limit", 45, 10, 90, "°/tick")
        .description("The most the walking view may turn in one tick, at any speed.")
        .linkedWhole({ it.maxTurnDegreesPerTick.toInt() }, { c, v -> c.maxTurnDegreesPerTick = v.toFloat() })
}
