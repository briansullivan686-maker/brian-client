package com.brian.pathwalker.module.impl

import com.brian.pathwalker.api.messaging.Chat
import com.brian.pathwalker.config.dsl.impl.category.ConfigCategory
import com.brian.pathwalker.config.theme.Theme
import com.brian.pathwalker.module.base.Links.linked
import com.brian.pathwalker.module.base.Module
import foo.starred.kontext.abstraction.client.extension.client
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Failsafes, first version: tells you in chat when the server moves you rather than you moving yourself, the things a
 * staff check or a lag-back does: a teleport, your view turned, your velocity set, a knockback from an explosion, the
 * held item changed, a screen opened, a new world. It only reports (nothing is stopped or answered yet).
 *
 * Fed from the packet handlers (mixin failsafe.ClientPacketListenerMixin), on the game thread, after each packet is
 * applied, so what it reports is what actually changed.
 */
object FailsafesModule : Module(
    "Failsafes",
    "Tells you in chat when the server teleports you, turns your view, sets your velocity and the like.",
    ConfigCategory.GENERAL,
    default = true
) {
    private val lockInput by config.switch("Lock mouse and keys while running", true)
        .description("While walking, teleporting, mining or farming: your mouse is let go and your movement, click and hotbar keys are ignored, so you can't knock it off. Stop and module keys still work.")
        .linked({ it.lockInput }, { c, v -> c.lockInput = v })
    private val teleport by config.switch("Teleport", true)
        .description("The server moved you.")
    private val minTeleport by config.slider("Smallest teleport", 1.0, 0.1, 20.0, "blocks", double = true)
        .description("Moves shorter than this are not reported (a small lag-back is a fraction of a block).")
    private val rotation by config.switch("View turned", true)
        .description("The server turned your view.")
    private val minTurn by config.slider("Smallest turn", 5.0, 0.5, 90.0, "°", double = true)
        .description("Turns smaller than this are not reported.")
    private val velocity by config.switch("Velocity", true)
        .description("The server set your velocity: a push, a launch, a knockback.")
    private val minVelocity by config.slider("Smallest velocity", 0.1, 0.01, 2.0, "blocks/tick", double = true)
        .description("Changes smaller than this are not reported (0.1 a tick is 2 blocks a second).")
    private val explosion by config.switch("Explosion knockback", true)
        .description("An explosion pushed you.")
    private val heldItem by config.switch("Held item changed", true)
        .description("The server changed which hotbar slot you hold.")
    private val screen by config.switch("Screen opened", false)
        .description("The server opened a screen (a chest, a menu) on you.")
    private val world by config.switch("World changed", true)
        .description("You were sent to another world or respawned.")
    private val sound by config.sound("Alert sound", "block.note_block.pling", enabled = true, pitch = 1.5f)

    private var x = 0.0
    private var y = 0.0
    private var z = 0.0
    private var yaw = 0f
    private var pitch = 0f
    private var slot = -1
    private var lastTeleportTick = -100

    private fun tick(): Int = client.player?.tickCount ?: 0

    private fun alert(what: String) {
        Chat.info("${Theme.Red.tag}Failsafe<r> $what")
        runCatching { sound.play() }
    }

    private fun f(v: Double) = String.format(Locale.ROOT, "%.1f", v)

    private fun angle(a: Float, b: Float): Float {
        var d = (b - a) % 360f
        if (d > 180f) d -= 360f
        if (d < -180f) d += 360f
        return d
    }

    /** Before a packet that may move or turn the player is applied: where they are and how they face. */
    @JvmStatic
    fun before() {
        val p = client.player ?: return
        x = p.x; y = p.y; z = p.z; yaw = p.yRot; pitch = p.xRot
        slot = p.inventory.selectedSlot
    }

    /** After a teleport packet (ClientboundPlayerPositionPacket). */
    @JvmStatic
    fun afterTeleport() {
        val p = client.player ?: return
        // The first placement in a world (joining, a respawn, a world change) is not the server moving you: a new player
        // entity starts its tick count at 0, so its first 2 seconds are left out.
        if (!enabled || tick() <= 40) return
        val moved = sqrt((p.x - x) * (p.x - x) + (p.y - y) * (p.y - y) + (p.z - z) * (p.z - z))
        val turned = maxOf(abs(angle(yaw, p.yRot)), abs(p.xRot - pitch))
        val parts = mutableListOf<String>()
        if (teleport && moved >= minTeleport) {
            parts += "teleported ${f(moved)} blocks, to ${f(p.x)} ${f(p.y)} ${f(p.z)}"
        }
        if (rotation && turned >= minTurn) parts += turnText(p.yRot, p.xRot)
        if (moved >= minTeleport) lastTeleportTick = tick()
        if (parts.isNotEmpty()) alert(parts.joinToString(", "))
    }

    /** After a rotation packet (ClientboundPlayerRotationPacket): the view only. */
    @JvmStatic
    fun afterRotation() {
        val p = client.player ?: return
        if (!enabled || !rotation || tick() <= 40) return
        val turned = maxOf(abs(angle(yaw, p.yRot)), abs(p.xRot - pitch))
        if (turned >= minTurn) alert(turnText(p.yRot, p.xRot))
    }

    private fun turnText(newYaw: Float, newPitch: Float): String {
        val dy = angle(yaw, newYaw)
        val dp = newPitch - pitch
        return "view turned ${if (dy >= 0) "+" else ""}${f(dy.toDouble())}° (pitch ${if (dp >= 0) "+" else ""}${f(dp.toDouble())}°)"
    }

    /** A velocity packet for the player (ClientboundSetEntityMotionPacket), before it is applied. */
    @JvmStatic
    fun motion(vx: Double, vy: Double, vz: Double) {
        val p = client.player ?: return
        if (!enabled || !velocity) return
        val v = p.deltaMovement
        val change = sqrt((vx - v.x) * (vx - v.x) + (vy - v.y) * (vy - v.y) + (vz - v.z) * (vz - v.z))
        val speed = sqrt(vx * vx + vy * vy + vz * vz)
        // A teleport is followed by its own "stand still": that is part of the teleport, already reported.
        if (speed < minVelocity && tick() - lastTeleportTick <= 2) return
        if (change >= minVelocity) {
            alert(String.format(Locale.ROOT, "velocity set to %.2f %.2f %.2f (%.1f blocks/s, a change of %.1f)", vx, vy, vz, speed * 20, change * 20))
        }
    }

    /** An explosion packet with a push for the player. */
    @JvmStatic
    fun explosion(kx: Double, ky: Double, kz: Double) {
        if (!enabled || !explosion) return
        val s = sqrt(kx * kx + ky * ky + kz * kz)
        if (s >= minVelocity) alert(String.format(Locale.ROOT, "explosion knockback %.2f %.2f %.2f", kx, ky, kz))
    }

    /** After the server set the held slot. */
    @JvmStatic
    fun afterHeldSlot() {
        val p = client.player ?: return
        if (!enabled || !heldItem) return
        val now = p.inventory.selectedSlot
        if (slot >= 0 && now != slot) alert("held item changed: slot ${slot + 1} to ${now + 1} (${p.mainHandItem.hoverName.string})")
    }

    @JvmStatic
    fun screenOpened(title: String) {
        if (enabled && screen) alert("screen opened: $title")
    }

    @JvmStatic
    fun worldChanged() {
        if (enabled && world) alert("world changed (respawn or a new world)")
    }
}
