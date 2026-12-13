package com.brian.pathwalker.module.impl

import com.brian.pathwalker.api.messaging.Chat
import com.brian.pathwalker.config.ConfigManager
import com.brian.pathwalker.config.dsl.impl.category.ConfigCategory
import com.brian.pathwalker.config.ui.ConfigUI
import com.brian.pathwalker.module.base.Links.linked
import com.brian.pathwalker.module.base.Links.linkedDecimal
import com.brian.pathwalker.module.base.Links.linkedWhole
import com.brian.pathwalker.module.base.Module
import com.pathwalker.PathWalkerClient
import com.pathwalker.gui.RouteVisualScreen
import foo.starred.kontext.abstraction.client.extension.client
import net.minecraft.core.BlockPos
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.HitResult

/**
 * Brian Client's travel: the route finder, the walker and the Aspect of the Void pilot (com.pathwalker). Its ON/OFF is
 * a master switch: off stops whatever trip is under way and no trip starts until it is on again
 * (PathWalkerClient.pathfindingOn). Every setting here is PathWalkerConfig's, the same ones the route screen (N) shows.
 */
object PathfindingModule : Module(
    "Pathfinding",
    "Finds the fastest safe route and walks it, or flies it by Aspect of the Void. Off: every trip stops and none starts.",
    ConfigCategory.MOVEMENT,
    default = true
) {
    // One line: the GUI does not wrap it.
    private val _help by config.information("How to use", "Type x y z, press Go. AOTV in hotbar: it teleports.")

    private val destination by config.input("Destination", "", "x y z").description("Where Go takes you: x y z, or x z to keep your height.")
    private val _go by config.button("Go") { go() }.description("Sets off for the destination.")
    private val _here by config.button("Use my position") { fillFrom(client.player?.blockPosition()) }.description("Puts where you stand in Destination.")
    private val _aim by config.button("Use crosshair block") { fillFromCrosshair() }.description("Puts the block you look at (the space above it) in Destination.")
    private val _stop by config.button("Stop") { PathWalkerClient.stopEverything("Stopped") }.description("Stops walking or teleporting.")

    private val teleport by config.group("Teleporting")
    private val useAotv by teleport.switch("Use Aspect of the Void", true)
        .description("Teleport with the Aspect of the Void in your hotbar; only what's left is walked.")
        .linked({ it.useAotv }, { c, v -> c.useAotv = v })
    private val reach by teleport.slider("Click reach (0 = auto)", 0, 0, 64, "blocks")
        .description("How far one click goes. 0: read from the item (8, plus 1 per Transmission Tuner) and checked in flight.")
        .linkedWhole({ it.aotvRangeBlocks.toInt() }, { c, v -> c.aotvRangeBlocks = v.toDouble() })

    private val walking by config.group("Walking")
    private val preferPaths by walking.switch("Prefer paths", true)
        .description("Keep to roads and floors unless leaving them saves a good deal.")
        .linked({ it.preferPaths }, { c, v -> c.preferPaths = v })
    private val humanWalking by walking.switch("Walk like a person", true)
        .description("Keeps off walls, faces the way it goes (never backwards or sideways) and holds a calm view. Off: the fastest line.")
        .linked({ it.humanWalking }, { c, v -> c.humanWalking = v })
    private val wallDistance by walking.slider("Distance from walls", 1.0, 0.0, 1.5, "blocks", double = true)
        .description("With Walk like a person: how far to keep from a wall beside you where there is room. 0: none.")
        .linkedDecimal({ it.wallDistance }, { c, v -> c.wallDistance = v })
    private val keepToMiddle by walking.switch("Keep to the middle", true)
        .description("Walk down the middle of a passage instead of along its wall or edge.")
        .linked({ it.keepToMiddle }, { c, v -> c.keepToMiddle = v })
    private val varyRoutes by walking.switch("Vary my routes", true)
        .description("Not the same line every time: each trip may take another route of about the same length, lean off the middle and bend a little.")
        .linked({ it.varyRoutes }, { c, v -> c.varyRoutes = v })
    private val routeVariety by walking.slider("Route variety", 1.0, 0.5, 2.0, "x", double = true)
        .description("How much routes vary when Vary my routes is on. 0.50x: a little. 2.00x: twice the usual. Only ever safe routes.")
        .linkedDecimal({ it.routeVariety }, { c, v -> c.routeVariety = v })
    private val parkour by walking.switch("Parkour jumps", true)
        .description("Jump gaps and up blocks where that is the quicker way.")
        .linked({ it.allowParkour }, { c, v -> c.allowParkour = v })
    private val sprintJumping by walking.switch("Sprint jumping", true)
        .description("Jump while sprinting on the straight, as players do.")
        .linked({ it.allowSprintJumping }, { c, v -> c.allowSprintJumping = v })
    private val pauseOnKeys by walking.switch("Pause when I press a key", true)
        .description("Any movement key of yours pauses the walk; /pathwalker resume carries on.")
        .linked({ it.pauseOnManualInput }, { c, v -> c.pauseOnManualInput = v })
    private val maxFall by walking.slider("Max safe fall", 3, 1, 6, "blocks")
        .description("The furthest drop a route may take.")
        .linkedWhole({ it.maxFallBlocks }, { c, v -> c.maxFallBlocks = v })
    private val safetyMargin by walking.slider("Safety margin", 0.2, 0.0, 0.3, "blocks", double = true)
        .description("How far in from a block's edge a landing should be.")
        .linkedDecimal({ it.safetyMargin }, { c, v -> c.safetyMargin = v })
    private val aggressiveness by walking.slider("Aggressiveness", 0.5, 0.0, 1.0, double = true)
        .description("0: cautious and steady. 1: takes every quick line it safely can.")
        .linkedDecimal({ it.aggressiveness }, { c, v -> c.aggressiveness = v })

    private val advanced by config.group("Advanced")
    private val predictive by advanced.switch("Predictive movement", true)
        .description("Plans the keys ahead (MPC). Off: the simpler follower.")
        .linked({ it.useMpc }, { c, v -> c.useMpc = v })
    private val expert by advanced.switch("Expert movement", true)
        .description("Independent keys, strategy commitment and curved corners. Off: the original v2 controller.")
        .linked({ it.expertMovement }, { c, v -> c.expertMovement = v })
    private val horizon by advanced.slider("Prediction horizon", 16, 10, 40, "ticks")
        .description("How far ahead the planner looks; it grows with speed on its own.")
        .linkedWhole({ it.horizonTicks }, { c, v -> c.horizonTicks = v })

    private val display by config.group("Display")
    private val showPath by display.switch("Show path", true)
        .description("Draw the route in the world.")
        .linked({ it.showPath }, { c, v -> c.showPath = v })
    private val statusHud by display.hud("Trip status HUD") {
        preview { TravelHud.preview(this) }
        constrain { TravelHud.WIDTH to TravelHud.height() }
        render { TravelHud.render(this) }
    }.description("Where you are going, how far, how fast, and how the trip ended. Move it with the arrows or /pathwalker hud.")
    private val _visuals by display.button("Route views…") { client.execute { client.gui.setScreen(RouteVisualScreen(ConfigUI)) } }
        .description("Which guidance views are drawn: the way on, its corridor, the plan, landings, alternatives and more.")

    init {
        // The ON/OFF pill is pathfinding's master switch.
        PathWalkerClient.pathfindingOn(enabled)
        TravelHud.init()
        observable.observe { on -> PathWalkerClient.pathfindingOn(on) }
    }

    private fun go() {
        val player = client.player ?: return
        val numbers = destination.trim().split(Regex("[\\s,]+")).filter { it.isNotEmpty() }.map { it.toIntOrNull() }
        if (numbers.isEmpty() || numbers.any { it == null } || numbers.size !in 2..3) {
            Chat.info("<#F38BA8>Destination must be x y z, or x z, in whole numbers")
            return
        }
        val goal = if (numbers.size == 3) BlockPos(numbers[0]!!, numbers[1]!!, numbers[2]!!) else BlockPos(numbers[0]!!, player.blockY, numbers[1]!!)
        client.execute {
            client.gui.setScreen(null)
            PathWalkerClient.navigation().setDestination(goal)
        }
    }

    private fun fillFrom(pos: BlockPos?) {
        if (pos == null) return
        ConfigManager.update("$_key.destination", "${pos.x} ${pos.y} ${pos.z}")
        client.execute { ConfigUI.rebuild() }
    }

    private fun fillFromCrosshair() {
        val player = client.player ?: return
        val hit = player.pick(256.0, 1.0f, false)
        if (hit is BlockHitResult && hit.type == HitResult.Type.BLOCK) {
            fillFrom(hit.blockPos.above())
        } else {
            Chat.info("<#F38BA8>No block in the crosshair")
        }
    }
}
