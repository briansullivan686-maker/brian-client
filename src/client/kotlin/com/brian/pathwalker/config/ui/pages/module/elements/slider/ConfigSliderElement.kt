/*
 * Adapted from Ionic (https://github.com/skies-starred/Ionic)
 * Copyright (c) 2025, Starred
 * All rights reserved.
 *
 * Use of this source code is governed by the BSD 3-Clause License;
 * see THIRD_PARTY_LICENSES.md. Modified for PathWalker.
 */

package com.brian.pathwalker.config.ui.pages.module.elements.slider

import com.mojang.blaze3d.platform.InputConstants
import foo.starred.cascade.animation.extension.impl.animate
import foo.starred.cascade.constraints.impl.data.PositionAlignment
import foo.starred.cascade.constraints.impl.position.AlignPositionConstraint
import foo.starred.cascade.constraints.impl.size.FixedSizeConstraint
import foo.starred.cascade.effects.impl.OutlineEffect
import foo.starred.cascade.events.impl.FocusEvent
import foo.starred.cascade.events.impl.MouseEvent
import foo.starred.cascade.graphics.extensions.rectangle.rounded.roundedRectangle
import foo.starred.cascade.graphics.font.CascadeFonts
import foo.starred.cascade.graphics.geometry.CascadeGeometricColor
import foo.starred.cascade.graphics.geometry.CascadeGeometricOffset
import foo.starred.cascade.graphics.geometry.CascadeGeometricRadius
import foo.starred.cascade.primitives.base.impl.IPrimitiveElement
import foo.starred.cascade.primitives.impl.RoundedRectanglePrimitive
import com.brian.pathwalker.config.ConfigManager
import com.brian.pathwalker.config.data.impl.ConfigSliderElementData
import com.brian.pathwalker.config.theme.Theme
import foo.starred.kontext.api.format.extension.color.brighten
import foo.starred.kontext.api.text.parser.impl.parse
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.network.chat.Component
import org.joml.Matrix3x2f
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds

open class ConfigSliderElement : RoundedRectanglePrimitive() {
    private var update: (Double) -> Unit = {}
    private var _component = Component.empty()
    private var _width = 0f

    var min: Double = 0.0
    var max: Double = 100.0

    var double: Boolean = false
        set(v) {
            if (field == v) return
            field = v
            fn()
        }

    var unit: String = ""
        set(v) {
            if (field == v) return
            field = v
            fn()
        }

    var value: Double = 0.0
        set(v) {
            val clamped = min(max(v, min), max)
            if (field == clamped) return

            field = clamped
            fn()
            update(clamped)
        }

    init {
        fn()

        color = CascadeGeometricColor(Theme.Surface0.argb)
        radius = CascadeGeometricRadius(4f)
        unfocus = false

        effect(OutlineEffect {
            color = CascadeGeometricColor(Theme.Surface1.argb)
            inset = false
        })

        on<FocusEvent.Gain> {
            animate(150.milliseconds) {
                ::color to CascadeGeometricColor(Theme.Surface1.argb)
            }

            effect<OutlineEffect>()?.color = CascadeGeometricColor(Theme.Lavender.argb)
        }

        on<FocusEvent.Lose> {
            animate(150.milliseconds) {
                ::color to CascadeGeometricColor(if (hovered) Theme.Surface1.argb else Theme.Surface0.argb)
            }

            effect<OutlineEffect>()?.color = CascadeGeometricColor(Theme.Surface1.argb)
        }

        on<MouseEvent.Press> {
            if (button != InputConstants.MOUSE_BUTTON_LEFT) return@on
            root.focused = self
            value(x)
            cancel()
        }

        on<MouseEvent.Release> {
            if (button != InputConstants.MOUSE_BUTTON_LEFT) return@on
            if (root.focused != self) return@on
            root.focused = null
            cancel()
        }

        on<MouseEvent.Move.Any> {
            if (root.focused != self) return@on
            value(x)
            cancel()
        }

        on<MouseEvent.Move.Enter> {
            if (root.focused == self) return@on

            animate(150.milliseconds) {
                ::color to CascadeGeometricColor(Theme.Surface1.argb)
            }
        }

        on<MouseEvent.Move.Exit> {
            if (root.focused == self) return@on

            animate(150.milliseconds) {
                ::color to CascadeGeometricColor(Theme.Surface0.argb)
            }
        }
    }

    override fun draw(graphics: GuiGraphicsExtractor) {
        if (root.focused == self) value(mouseX.toDouble())
        super.draw(graphics)

        val value0 = if (max > min) ((value - min) / (max - min)).toFloat() else 0f
        if (value0 > 0f) {
            val pose = Matrix3x2f(graphics.pose())
            val scissor = graphics.scissorStack.peek()
            // The part filled, quieter than the figure written over it.
            graphics.roundedRectangle(x, y, width * value0, height, Theme.Lavender.alpha(0.42f), radius, pose, scissor)
        }

        val font = CascadeFonts.sans
        val height0 = font.regular.height * 10f

        val x1 = x + (width / 2f) - (_width / 2f)
        val y1 = y + (height / 2f) - (height0 / 2f)

        font.extract(graphics, _component, x1, y1, Theme.Text.argb, true, 10f)
    }

    fun update(block: (Double) -> Unit) {
        update = block
    }

    private fun value(x0: Double) {
        val value1 = min + ((x0 - x) / width).coerceIn(0.0, 1.0) * (max - min)
        value = if (double) (value1 * 100.0).roundToInt() / 100.0 else value1.roundToInt().toDouble()
    }

    private fun fn() {
        val display = if (double) String.format("%.2f", value) else value.roundToInt().toString()
        val suffix = if (unit.isNotEmpty()) " $unit" else ""

        _component = (display + suffix).parse()
        _width = CascadeFonts.sans.width(_component, 10f)
    }

    companion object {
        fun of(parent: IPrimitiveElement<*>, config: ConfigSliderElementData) {
            ConfigSliderElement().apply {
                position = AlignPositionConstraint(PositionAlignment.END, PositionAlignment.CENTER)
                offset = CascadeGeometricOffset(-8f, 0f)
                size = FixedSizeConstraint(100f, 14f)
                min = config.min
                max = config.max
                double = config.double
                unit = config.unit
                value = (ConfigManager.get(config.key) as? Number)?.toDouble() ?: config.default

                attach(parent)
                update {
                    ConfigManager.update(config.key, it)
                }
            }
        }
    }
}
