package com.brian.pathwalker.dev

import com.brian.pathwalker.PathWalker
import com.brian.pathwalker.config.ConfigManager
import com.brian.pathwalker.module.impl.qol.*
import com.brian.pathwalker.event.impl.InputEvent
import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.Minecraft
import net.minecraft.client.Screenshot
import net.minecraft.client.gui.screens.inventory.InventoryScreen
import net.minecraft.client.input.KeyEvent
import net.minecraft.client.player.LocalPlayer
import kotlin.math.abs

/**
 * The QOL modules tried one by one in the private test world (PATHWALKER_QOL_CHECK, driven by SandTest): each is switched
 * on, made to act, and what it did is checked or photographed. [tick] returns true once all are done; the Sand Miner
 * then runs with the HUD boxes up, for the pickup log and a picture of them all.
 */
object QolCheck {
    private var k = 0
    private val problems = mutableListOf<String>()
    private var fov0 = 0f
    private var slot0 = 0

    private fun log(text: String) = PathWalker.LOGGER.info("[qol-check] {}", text)

    private fun check(what: String, ok: Boolean, got: Any?) {
        if (!ok) problems += "$what: $got"
        log("$what: $got: ${if (ok) "ok" else "WRONG"}")
    }

    fun shot(mc: Minecraft, name: String) {
        log("screenshot $name")
        Screenshot.grab(mc, false)
    }

    private fun command(mc: Minecraft, text: String) {
        val server = mc.singleplayerServer ?: return
        server.execute { server.commands.performPrefixedCommand(server.createCommandSourceStack().withSuppressedOutput(), text) }
    }

    private fun fov(mc: Minecraft): Float = mc.gameRenderer.mainCamera().fov

    private fun press(key: Int) {
        InputEvent.Keyboard.Press(KeyEvent(key, 0, 0)).post()
    }

    /** One tick of the check; true when it is over. */
    fun tick(mc: Minecraft, player: LocalPlayer): Boolean {
        k++
        when (k) {
            // Fullbright: the same view at midnight without it and with it.
            1 -> { command(mc, "time set midnight"); player.xRot = 5f }
            30 -> shot(mc, "night-plain")
            31 -> FullbrightModule.observable.value = true
            50 -> shot(mc, "night-fullbright")
            51 -> { FullbrightModule.observable.value = false; command(mc, "time set noon") }

            // Zoom: the key held, the wheel turned, the key let go.
            60 -> { fov0 = fov(mc); ZoomModule.observable.value = true; ZoomModule.forceHeld = true }
            90 -> { check("zoom 4x", abs(fov0 / fov(mc) - 4f) < 0.05f, "fov ${fov0} -> ${fov(mc)}"); shot(mc, "zoom") }
            91 -> {
                slot0 = player.inventory.selectedSlot
                mc.mouseHandler.onScroll(mc.window.handle(), 0.0, 1.0)
            }
            110 -> {
                check("scroll zooms in (5x)", abs(fov0 / fov(mc) - 5f) < 0.06f, "fov ${fov(mc)}")
                check("scroll leaves the hotbar", player.inventory.selectedSlot == slot0, "slot ${player.inventory.selectedSlot}")
                ZoomModule.forceHeld = false
            }
            135 -> { check("zoom let go", abs(fov(mc) - fov0) < 0.05f, "fov ${fov(mc)}"); ZoomModule.observable.value = false }

            // Toggle Sneak: one press sneaks, the next stops.
            140 -> { ToggleSneakModule.observable.value = true; press(InputConstants.KEY_LSHIFT) }
            150 -> { check("toggle sneak on", player.isShiftKeyDown, "sneaking ${player.isShiftKeyDown}"); shot(mc, "sneak") }
            151 -> press(InputConstants.KEY_LSHIFT)
            160 -> { check("toggle sneak off", !player.isShiftKeyDown, "sneaking ${player.isShiftKeyDown}"); ToggleSneakModule.observable.value = false }

            // Low Durability Warning: an iron shovel with 10 uses left, then 3.
            165 -> {
                DurabilityWarningModule.observable.value = true
                player.inventory.selectedSlot = 0
                command(mc, "item replace entity @a hotbar.0 with minecraft:iron_shovel[minecraft:damage=240]")
            }
            180 -> check("durability warning", DurabilityWarningModule.lastWarning?.endsWith("10 uses left") == true, DurabilityWarningModule.lastWarning)
            181 -> command(mc, "item replace entity @a hotbar.0 with minecraft:iron_shovel[minecraft:damage=247]")
            195 -> { check("last uses warning", DurabilityWarningModule.lastWarning?.endsWith("3 uses left") == true, DurabilityWarningModule.lastWarning); shot(mc, "durability") }
            196 -> { command(mc, "item replace entity @a hotbar.0 with minecraft:air"); player.inventory.selectedSlot = 3 }

            // No Fire Overlay: on fire, as the game draws it, lower and fainter, then hidden.
            200 -> {
                val server = mc.singleplayerServer
                server?.execute { server.playerList.getPlayer(player.uuid)?.remainingFireTicks = 400 }
                player.xRot = 0f
            }
            210 -> shot(mc, "fire-vanilla")
            211 -> FireOverlayModule.observable.value = true
            220 -> shot(mc, "fire-lower")
            221 -> ConfigManager.update("noFireOverlay.mode", 1)
            230 -> { check("fire hidden", FireOverlayModule.hidden(), FireOverlayModule.hidden()); shot(mc, "fire-hidden") }
            231 -> {
                ConfigManager.update("noFireOverlay.mode", 0)
                val server = mc.singleplayerServer
                server?.execute { server.playerList.getPlayer(player.uuid)?.remainingFireTicks = 0 }
            }

            // Hide Hurt Shake: the hurt shake started (the God Potion stops real damage) without it, then with it, a picture two ticks after each.
            240 -> { player.hurtTime = 10; player.hurtDuration = 10 }
            243 -> shot(mc, "hurt-plain")
            260 -> { HurtShakeModule.observable.value = true; player.hurtTime = 10; player.hurtDuration = 10 }
            263 -> shot(mc, "hurt-hidden")

            // Inventory Search: the box over the inventory, "shovel" typed.
            270 -> { InventorySearchModule.observable.value = true; mc.gui.setScreen(InventoryScreen(player)) }
            275 -> { check("search box shown", InventorySearchModule.boxShown, InventorySearchModule.boxShown); InventorySearchModule.search("shovel") }
            285 -> shot(mc, "search")
            290 -> mc.gui.setScreen(null)

            // The HUD boxes, and the pickup log given sand straight into the inventory (as Hypixel does).
            291 -> for (m in listOf(CoordinatesModule, FpsPingModule, ClockModule, PickupLogModule)) m.observable.value = true
            295 -> command(mc, "give @a minecraft:sand 12")
            300 -> command(mc, "give @a minecraft:sand 20")
            305 -> {
                check("pickup log adds up", PickupLogModule.shown("Sand") == 32, PickupLogModule.shown("Sand"))
                shot(mc, "hud")
            }
            306 -> {
                log("RESULT " + if (problems.isEmpty()) "all QOL checks passed" else "${problems.size} problem(s): $problems")
                return true
            }
        }
        return false
    }
}
