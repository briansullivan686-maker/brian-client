/*
 * Adapted from Ionic (https://github.com/skies-starred/Ionic)
 * Copyright (c) 2025, Starred
 * All rights reserved.
 *
 * Use of this source code is governed by the BSD 3-Clause License;
 * see THIRD_PARTY_LICENSES.md. Modified for PathWalker.
 */

package com.brian.pathwalker.config.ui.pages.main

import foo.starred.cascade.constraints.impl.data.PositionAnchor
import foo.starred.cascade.constraints.impl.position.AnchorPositionConstraint
import foo.starred.cascade.constraints.impl.position.FixedPositionConstraint
import foo.starred.cascade.constraints.impl.size.FixedSizeConstraint
import foo.starred.cascade.effects.impl.OutlineEffect
import foo.starred.cascade.graphics.geometry.CascadeGeometricColor
import foo.starred.cascade.graphics.geometry.CascadeGeometricOffset
import foo.starred.cascade.graphics.geometry.CascadeGeometricRadius
import foo.starred.cascade.primitives.impl.RoundedRectanglePrimitive.Companion.roundedRectangle
import foo.starred.cascade.primitives.impl.TextPrimitive.Companion.text
import foo.starred.cascade.wrappers.text.impl.CascadeTextWrapper
import com.brian.pathwalker.config.theme.Theme
import com.brian.pathwalker.config.ui.ConfigUI.right
import foo.starred.kontext.api.text.parser.impl.parse

/**
 * Landing page shown for [com.brian.pathwalker.config.dsl.impl.category.ConfigCategory.INFO].
 * Edit the strings below to change what the first page of the GUI says.
 */
object ConfigInfoPage {
    private val usage: List<String> = listOf(
        "- Press Right Shift or run /pathwalker to open this menu",
        "- Run /pathwalker hud to open the HUD editor",
        "- Settings save to config/pathwalker/config.json",
    )

    private val tips: List<String> = listOf(
        "Pick a category on the left, then a module in the middle column",
        "Click ON/OFF to toggle a module, click its name for settings",
        "See module/impl/PathWalkerModule.kt for every option type",
    )

    fun fn() {
        val card0 = card(FixedPositionConstraint(10f, 10f), "<bold>${Theme.Lavender.tag}Brian ${Theme.Mauve.tag}Client ${Theme.Text.tag}Configuration", usage)
        card(AnchorPositionConstraint({ card0 }, PositionAnchor.BELOW), "<bold>Getting started", tips.map { "- $it" })
    }

    private fun card(position0: foo.starred.cascade.constraints.base.IPositionConstraint, title: String, lines: List<String>) = roundedRectangle {
        position = position0
        if (position0 is AnchorPositionConstraint) offset = CascadeGeometricOffset(0f, 10f)
        size = FixedSizeConstraint(482f, 96f)
        color = CascadeGeometricColor(Theme.Surface0.alpha(0.3f))
        radius = CascadeGeometricRadius(4f)

        effect(OutlineEffect {
            color = CascadeGeometricColor(Theme.Lavender.alpha(0.18f))
            inset = false
        })

        attach(right)
        adopt(text {
            wrapper = CascadeTextWrapper
            text = title.parse()
            textSize = 18f
            color = CascadeGeometricColor(Theme.Text.argb)
            position = FixedPositionConstraint(14f, 14f)
        })

        var y0 = 40f
        for (line in lines) {
            adopt(text {
                wrapper = CascadeTextWrapper
                text = line.parse()
                textSize = 12f
                color = CascadeGeometricColor(Theme.Subtext0.argb)
                position = FixedPositionConstraint(14f, y0)
            })

            y0 += 16f
        }
    }
}
