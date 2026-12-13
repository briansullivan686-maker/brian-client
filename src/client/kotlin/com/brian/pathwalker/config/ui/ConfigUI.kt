/*
 * Adapted from Ionic (https://github.com/skies-starred/Ionic)
 * Copyright (c) 2025, Starred
 * All rights reserved.
 *
 * Use of this source code is governed by the BSD 3-Clause License;
 * see THIRD_PARTY_LICENSES.md. Modified for PathWalker.
 */

package com.brian.pathwalker.config.ui

import foo.starred.cascade.constraints.base.IPositionConstraint
import foo.starred.cascade.constraints.base.ISizeConstraint
import foo.starred.cascade.constraints.impl.data.PositionAlignment
import foo.starred.cascade.constraints.impl.position.AlignPositionConstraint
import foo.starred.cascade.constraints.impl.position.CenterPositionConstraint
import foo.starred.cascade.constraints.impl.position.FixedPositionConstraint
import foo.starred.cascade.constraints.impl.size.FixedSizeConstraint
import foo.starred.cascade.effects.impl.BackdropBlurEffect
import foo.starred.cascade.effects.impl.OutlineEffect
import foo.starred.cascade.graphics.font.CascadeFonts
import foo.starred.cascade.graphics.geometry.CascadeGeometricColor
import foo.starred.cascade.graphics.geometry.CascadeGeometricOffset
import foo.starred.cascade.graphics.geometry.CascadeGeometricRadius
import foo.starred.cascade.graphics.geometry.CascadeGeometricResolution
import foo.starred.cascade.primitives.base.impl.IPrimitiveElement
import foo.starred.cascade.primitives.impl.ContainerPrimitive.Companion.container
import foo.starred.cascade.primitives.impl.RectanglePrimitive
import foo.starred.cascade.primitives.impl.RectanglePrimitive.Companion.rectangle
import foo.starred.cascade.primitives.impl.RoundedRectanglePrimitive
import foo.starred.cascade.primitives.impl.RoundedRectanglePrimitive.Companion.roundedRectangle
import foo.starred.cascade.primitives.impl.ScrollablePrimitive
import foo.starred.cascade.primitives.impl.ScrollablePrimitive.Companion.scrollable
import foo.starred.cascade.primitives.impl.TextPrimitive
import foo.starred.cascade.primitives.impl.TextPrimitive.Companion.text
import foo.starred.cascade.screen.CascadeScreen
import foo.starred.cascade.wrappers.text.impl.CascadeTextWrapper
import com.brian.pathwalker.config.hud.ui.HudElementEditorUI
import com.brian.pathwalker.config.theme.Theme
import com.brian.pathwalker.config.ui.pages.main.ConfigCategories
import com.brian.pathwalker.config.ui.pages.module.ConfigModules
import com.brian.pathwalker.config.ui.pages.module.ConfigModulesNavigationState
import com.brian.pathwalker.config.ui.pages.module.elements.input.ConfigInputElement
import com.brian.pathwalker.config.ui.pages.module.elements.input.ConfigInputElement.Companion.configInputElement
import foo.starred.kontext.abstraction.gui.MinecraftGui
import foo.starred.kontext.api.text.parser.impl.parse
import net.minecraft.client.gui.GuiGraphicsExtractor

object ConfigUI : CascadeScreen("Void", CascadeGeometricResolution.FHD.of(2f)) {
    private lateinit var text: TextPrimitive
    private lateinit var tooltip: RoundedRectanglePrimitive

    lateinit var search: ConfigInputElement
        private set

    lateinit var left: RoundedRectanglePrimitive
        private set

    lateinit var right0: RoundedRectanglePrimitive
        private set

    lateinit var modules: ScrollablePrimitive
        private set

    lateinit var divider: RectanglePrimitive
        private set

    lateinit var right: ScrollablePrimitive
        private set

    init {
        build()
    }

    /**
     * Throws away every element and builds the GUI again from the current [Theme].
     * Called when the theme changes; keeps the current category and module open, scrolled as they were.
     */
    fun rebuild() = ConfigUIPlace.keepingScroll {
        scene.children.toList().forEach { it.detach() }
        build()
    }

    private fun build() {
        text = text {
            wrapper = CascadeTextWrapper
            textSize = 10f
            color = CascadeGeometricColor(Theme.Text.argb)
            position = AlignPositionConstraint(PositionAlignment.START, PositionAlignment.START)
            offset = CascadeGeometricOffset(4f, 4f)
        }

        tooltip = object : RoundedRectanglePrimitive() {
            override fun draw(graphics: GuiGraphicsExtractor) {
                graphics.nextStratum()
                super.draw(graphics)
            }
        }.apply {
            color = CascadeGeometricColor(Theme.Base.argb)
            radius = CascadeGeometricRadius(4f)
            visible = false
            interact = false

            size = object : ISizeConstraint {
                override fun _width(element: IPrimitiveElement<*>, parent: IPrimitiveElement<*>): Float = CascadeFonts.sans.width(text.text, 10f) + 8f
                override fun _height(element: IPrimitiveElement<*>, parent: IPrimitiveElement<*>): Float = (CascadeFonts.sans.regular.height * 10f) + 8f
            }

            effect(OutlineEffect {
                color = CascadeGeometricColor(Theme.Surface1.argb)
                inset = false
            })

            adopt(text)
        }
        val panel = container {
            position = CenterPositionConstraint()
            size = FixedSizeConstraint(650f, 350f)

            attach(scene)
        }

        roundedRectangle {
            position = FixedPositionConstraint(0f, 0f)
            size = FixedSizeConstraint(140f, 32f)
            color = CascadeGeometricColor(Theme.Mantle.alpha(0.88f))
            radius = CascadeGeometricRadius(5f)

            effect(BackdropBlurEffect {
                blur = 12f
                color = CascadeGeometricColor(Theme.Mantle.alpha(0.40f))
                radius = CascadeGeometricRadius(5f)
            })

            effect(OutlineEffect {
                color = CascadeGeometricColor(Theme.Lavender.alpha(0.18f))
                inset = false
            })

            attach(panel)
            // The mark and the name, side by side in the middle of the box.
            VoidLogo.attach(this, 30f, 7f, 18f)
            adopt(text {
                wrapper = CascadeTextWrapper
                text = "<bold>VOID".parse()
                textSize = 16f
                color = CascadeGeometricColor(Theme.Text.argb)
                position = AlignPositionConstraint(PositionAlignment.START, PositionAlignment.CENTER)
                offset = CascadeGeometricOffset(58f, 0f)
            })
        }

        roundedRectangle {
            position = FixedPositionConstraint(148f, 0f)
            size = FixedSizeConstraint(502f, 32f)
            color = CascadeGeometricColor(Theme.Mantle.alpha(0.88f))
            radius = CascadeGeometricRadius(5f)

            effect(BackdropBlurEffect {
                blur = 12f
                color = CascadeGeometricColor(Theme.Mantle.alpha(0.40f))
                radius = CascadeGeometricRadius(5f)
            })

            effect(OutlineEffect {
                color = CascadeGeometricColor(Theme.Lavender.alpha(0.18f))
                inset = false
            })

            attach(panel)
            adopt(ConfigModulesNavigationState.fn())
            adopt(configInputElement {
                position = AlignPositionConstraint(PositionAlignment.START, PositionAlignment.CENTER)
                offset = CascadeGeometricOffset(8f, 0f)
                size = FixedSizeConstraint(180f, 18f)
                placeholder = "Search..."
                color = CascadeGeometricColor(Theme.Surface0.alpha(0.45f))

                update {
                    ConfigModules.active = null
                    ConfigModules.fn()
                }
            }.also { search = it })
        }

        left = roundedRectangle {
            position = FixedPositionConstraint(0f, 40f)
            size = FixedSizeConstraint(140f, 310f)
            color = CascadeGeometricColor(Theme.Mantle.alpha(0.88f))
            radius = CascadeGeometricRadius(5f)

            effect(BackdropBlurEffect {
                blur = 12f
                color = CascadeGeometricColor(Theme.Mantle.alpha(0.40f))
                radius = CascadeGeometricRadius(5f)
            })

            effect(OutlineEffect {
                color = CascadeGeometricColor(Theme.Lavender.alpha(0.18f))
                inset = false
            })

            attach(panel)
        }

        right0 = roundedRectangle {
            position = FixedPositionConstraint(148f, 40f)
            size = FixedSizeConstraint(502f, 310f)
            color = CascadeGeometricColor(Theme.Mantle.alpha(0.88f))
            radius = CascadeGeometricRadius(5f)

            effect(BackdropBlurEffect {
                blur = 12f
                color = CascadeGeometricColor(Theme.Mantle.alpha(0.40f))
                radius = CascadeGeometricRadius(5f)
            })

            effect(OutlineEffect {
                color = CascadeGeometricColor(Theme.Lavender.alpha(0.18f))
                inset = false
            })

            attach(panel)
        }

        modules = scrollable {
            position = FixedPositionConstraint(0f, 0f)
            size = FixedSizeConstraint(205f, 310f)
            attach(right0)
        }

        divider = rectangle {
            position = FixedPositionConstraint(205f, 6f)
            size = FixedSizeConstraint(1f, 298f)
            color = CascadeGeometricColor(Theme.Surface1.alpha(0.35f))
            interact = false
            attach(right0)
        }

        right = scrollable {
            position = FixedPositionConstraint(206f, 0f)
            size = FixedSizeConstraint(296f, 310f)
            attach(right0)
        }

        ConfigCategories.fn()
        ConfigModules.fn()

        tooltip.attach(scene)
    }

    fun show(text0: String, x: Double, y: Double) {
        text.text = text0.parse()
        tooltip.visible = true

        tooltip.position = object : IPositionConstraint {
            override fun _x(element: IPrimitiveElement<*>, parent: IPrimitiveElement<*>): Float {
                val i0 = x.toFloat() + 5f
                val i1 = element.width
                return if (i0 + i1 > scene.width) (scene.width - i1 - 4f).coerceAtLeast(0f) else i0
            }

            override fun _y(element: IPrimitiveElement<*>, parent: IPrimitiveElement<*>): Float {
                val i0 = y.toFloat() + 5f
                val i1 = element.height
                return if (i0 + i1 > scene.height) (y.toFloat() - i1 - 2f).coerceAtLeast(0f) else i0
            }
        }
    }

    fun hide() {
        tooltip.visible = false
    }

    override fun onClose() {
        hide()
        super.onClose()
    }

    /** However it is closed (Esc, ×, Go, another screen): the GUI opens on this page next time. */
    override fun removed() {
        super.removed()
        ConfigUIPlace.rememberAll()
    }
}
